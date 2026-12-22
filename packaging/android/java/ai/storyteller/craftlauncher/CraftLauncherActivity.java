package ai.storyteller.craftlauncher;

import android.app.Activity;
import android.app.NativeActivity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.StatFs;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.system.Os;
import android.text.InputType;
import android.util.Log;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import android.content.ClipData;
import android.provider.OpenableColumns;
import android.view.WindowInsetsController;

public class CraftLauncherActivity extends NativeActivity {
    private static final String TAG = "CraftLauncher";
    private static final String ACTION_INSTALL_RESULT = "ai.storyteller.craftlauncher.INSTALL_RESULT";
    private static final String EXTRA_APP_ID = "craft_app_id";
    private static final String EXTRA_APK_PATH = "craft_apk_path";
    private static final String NOTIF_CHANNEL_ID = "craft_updates";
    private static final String PREFS_SHARED_FONTS = "craft_shared_fonts";
    private static final int REQ_SHARED_FONTS = 0x4F01;
    private static final int REQ_POST_NOTIFICATIONS = 0x4F02;
    private static final int REQ_INSTALL_FONTS = 0x4F03;
    private static final int MAX_REDIRECTS = 6;

    static {
        System.loadLibrary("craft_launcher_android");
    }

    private static native void nativeRegisterActivity(CraftLauncherActivity activity);
    private static native void nativeOnSafeAreaInsets(int left, int top, int right, int bottom);
    private static native void nativeOnResume();
    private static native void nativeOnDownloadProgress(String appId, long done, long total);
    private static native void nativeOnDownloadReady(String appId, String label);
    private static native void nativeOnInstallPhase(String appId);
    private static native void nativeOnLinksChanged();
    private static native void nativeOnJobFinished(String appId, boolean ok, String message);

    private static volatile boolean nativeLoaded = true;

    static void deliverDownloadProgress(String appId, long done, long total) {
        if (!nativeLoaded) {
            return;
        }
        try {
            nativeOnDownloadProgress(appId, done, total);
        } catch (Throwable ignored) {
        }
    }

    static void deliverDownloadReady(String appId, String label) {
        if (!nativeLoaded) {
            return;
        }
        try {
            nativeOnDownloadReady(appId, label);
        } catch (Throwable ignored) {
        }
    }

    static void deliverLinksChanged() {
        if (!nativeLoaded) {
            return;
        }
        try {
            nativeOnLinksChanged();
        } catch (Throwable ignored) {
        }
    }

    static void deliverJobFinished(String appId, boolean ok, String message) {
        if (!nativeLoaded) {
            return;
        }
        try {
            nativeOnJobFinished(appId, ok, message);
        } catch (Throwable ignored) {
        }
    }

    private final ExecutorService downloadExecutor = Executors.newCachedThreadPool();
    private final ConcurrentHashMap<String, PendingInstall> pendingInstalls = new ConcurrentHashMap<>();
    private final AtomicInteger pendingRequestSeq = new AtomicInteger(1000);
    private final AtomicInteger notifIdSeq = new AtomicInteger(200);
    private final AtomicBoolean syncingFonts = new AtomicBoolean(false);

    private EditText imeBridgeView;
    private boolean receiverRegistered = false;

    private static final class PendingInstall {
        final String appId;
        final String packageName;
        final File apkFile;
        final boolean waitingUninstall;

        PendingInstall(String appId, String packageName, File apkFile, boolean waitingUninstall) {
            this.appId = appId;
            this.packageName = packageName;
            this.apkFile = apkFile;
            this.waitingUninstall = waitingUninstall;
        }
    }

    private final BroadcastReceiver installReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !ACTION_INSTALL_RESULT.equals(intent.getAction())) {
                return;
            }
            final String appId = intent.getStringExtra(EXTRA_APP_ID);
            final String apkPath = intent.getStringExtra(EXTRA_APK_PATH);
            final int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            final String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);

            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                @SuppressWarnings("deprecation")
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        startActivity(confirm);
                    } catch (Throwable t) {
                        Log.e(TAG, "Failed to launch installer confirmation", t);
                        if (appId != null) {
                            nativeOnJobFinished(appId, false, "Não foi possível abrir o instalador do Android.");
                        }
                    }
                } else if (appId != null) {
                    nativeOnJobFinished(appId, false, "Instalador do Android não retornou confirmação.");
                }
                return;
            }

            if (appId == null) {
                return;
            }
            if (status == PackageInstaller.STATUS_SUCCESS) {
                DownloadService.clearReadyApk(context, appId, apkPath);
                nativeOnJobFinished(appId, true, "");
                nativeOnResume();
            } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
                // Keep the downloaded APK so the user can retry installing without re-downloading.
                nativeOnJobFinished(appId, false, "install-cancelled");
            } else {
                String friendly = (msg != null && !msg.isEmpty())
                        ? ("Falha na instalação: " + msg)
                        : ("Falha na instalação (código " + status + ").");
                nativeOnJobFinished(appId, false, friendly);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        initAndroidEnv();
        super.onCreate(savedInstanceState);
        nativeRegisterActivity(this);
        registerInstallReceiver();
        installWindowInsetsListener();
        ensureImeBridgeView();
    }

    private void initAndroidEnv() {
        try {
            File home = getFilesDir();
            File xdgData = new File(home, ".local/share");
            File xdgConfig = new File(home, ".config");
            File artcraftFonts = new File(xdgData, "artcraft/fonts");
            File localFonts = new File(xdgData, "fonts");
            if (!artcraftFonts.exists()) {
                //noinspection ResultOfMethodCallIgnored
                artcraftFonts.mkdirs();
            }
            if (!localFonts.exists()) {
                //noinspection ResultOfMethodCallIgnored
                localFonts.mkdirs();
            }
            if (!xdgConfig.exists()) {
                //noinspection ResultOfMethodCallIgnored
                xdgConfig.mkdirs();
            }
            Os.setenv("HOME", home.getAbsolutePath(), true);
            Os.setenv("XDG_DATA_HOME", xdgData.getAbsolutePath(), true);
            Os.setenv("XDG_CONFIG_HOME", xdgConfig.getAbsolutePath(), true);
        } catch (Throwable t) {
            Log.w(TAG, "initAndroidEnv failed", t);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        nativeRegisterActivity(this);
        nativeOnResume();
        resumePendingInstallsIfReady();
        syncFontsToSharedFolder();
    }

    @Override
    protected void onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(installReceiver);
            } catch (Throwable ignored) {
            }
            receiverRegistered = false;
        }
        downloadExecutor.shutdownNow();
        super.onDestroy();
    }

    private void registerInstallReceiver() {
        if (receiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(ACTION_INSTALL_RESULT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(installReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(installReceiver, filter);
        }
        receiverRegistered = true;
    }

    private void installWindowInsetsListener() {
        View decor = getWindow().getDecorView();
        if (decor == null) {
            return;
        }
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            int left = 0;
            int top = 0;
            int right = 0;
            int bottom = 0;
            if (Build.VERSION.SDK_INT >= 28) {
                DisplayCutout cutout = insets.getDisplayCutout();
                if (cutout != null) {
                    left = Math.max(left, cutout.getSafeInsetLeft());
                    top = Math.max(top, cutout.getSafeInsetTop());
                    right = Math.max(right, cutout.getSafeInsetRight());
                    bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                }
            }
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
                left = Math.max(left, sys.left);
                top = Math.max(top, sys.top);
                right = Math.max(right, sys.right);
                bottom = Math.max(bottom, sys.bottom);
            } else {
                @SuppressWarnings("deprecation")
                int st = insets.getSystemWindowInsetTop();
                @SuppressWarnings("deprecation")
                int sb = insets.getSystemWindowInsetBottom();
                @SuppressWarnings("deprecation")
                int sl = insets.getSystemWindowInsetLeft();
                @SuppressWarnings("deprecation")
                int sr = insets.getSystemWindowInsetRight();
                left = Math.max(left, sl);
                top = Math.max(top, st);
                right = Math.max(right, sr);
                bottom = Math.max(bottom, sb);
            }
            nativeOnSafeAreaInsets(left, top, right, bottom);
            return v.onApplyWindowInsets(insets);
        });
        decor.requestApplyInsets();
    }

    private void ensureImeBridgeView() {
        runOnUiThread(() -> {
            if (imeBridgeView != null) {
                return;
            }
            EditText edit = new EditText(this);
            edit.setAlpha(0.0f);
            edit.setBackground(null);
            edit.setCursorVisible(false);
            edit.setSingleLine(true);
            edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            edit.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(1, 1, Gravity.TOP | Gravity.START);
            ViewGroup content = findViewById(android.R.id.content);
            if (content != null) {
                content.addView(edit, lp);
            }
            imeBridgeView = edit;
        });
    }

    public String listCraftLinksJson() {
        return CraftLinkProvider.readLinksJson(this);
    }

    public String listLivePeersJson() {
        return CraftLinkProvider.readPeersJson(this);
    }

    public boolean deleteCraftLink(String linkId) {
        boolean ok = CraftLinkProvider.deleteLinkById(this, linkId);
        if (ok) {
            deliverLinksChanged();
        }
        return ok;
    }

    public int getServedFontsCount() {
        return CraftLinkProvider.countLocalFonts(this);
    }

    public String getFilesDirPath() {
        return getFilesDir().getAbsolutePath();
    }

    public String getDeviceLocale() {
        return Locale.getDefault().toLanguageTag();
    }

    public String queryInstalledPackage(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return null;
        }
        try {
            PackageManager pm = getPackageManager();
            @SuppressWarnings("deprecation")
            PackageInfo info = pm.getPackageInfo(packageName, 0);
            if (info == null) {
                return null;
            }
            String verName = info.versionName != null ? info.versionName : "0.0.0";
            long verCode;
            if (Build.VERSION.SDK_INT >= 28) {
                verCode = info.getLongVersionCode();
            } else {
                @SuppressWarnings("deprecation")
                int legacy = info.versionCode;
                verCode = legacy;
            }
            return verName + "|" + verCode;
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "queryInstalledPackage failed for " + packageName, t);
            return null;
        }
    }

    public String httpGetCached(String urlStr, String etag) {
        HttpURLConnection conn = null;
        try {
            conn = openFollowingRedirects(urlStr, "application/vnd.github+json", etag, null);
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                return "304";
            }
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String body = stream != null ? readAllUtf8(stream) : "";
            if (code < 200 || code >= 300) {
                return "ERR:GitHub HTTP " + code;
            }
            String respEtag = conn.getHeaderField("ETag");
            if (respEtag == null) {
                respEtag = "";
            }
            return "200|" + respEtag + "\n" + body;
        } catch (Throwable t) {
            return "ERR:" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    public String getStorageInfo() {
        try {
            File apkDir = new File(getFilesDir(), "apks");
            long cacheBytes = sumDirBytes(apkDir);
            StatFs stat = new StatFs(getCacheDir().getAbsolutePath());
            long free = stat.getAvailableBytes();
            long total = stat.getTotalBytes();
            return apkDir.getAbsolutePath() + "|" + cacheBytes + "|" + free + "|" + total;
        } catch (Throwable t) {
            return null;
        }
    }

    private static long sumDirBytes(File dir) {
        if (dir == null || !dir.exists()) {
            return 0L;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return 0L;
        }
        long total = 0L;
        for (File f : files) {
            if (f.isFile()) {
                total += f.length();
            } else if (f.isDirectory()) {
                total += sumDirBytes(f);
            }
        }
        return total;
    }

    public void clearDownloadCache() {
        File apkDir = new File(getFilesDir(), "apks");
        deleteDirContents(apkDir);
        getSharedPreferences(DownloadService.PREFS_READY_APKS, MODE_PRIVATE).edit().clear().apply();
    }

    private static void deleteDirContents(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                deleteDirContents(f);
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    public void showNotification(final String title, final String body) {
        runOnUiThread(() -> {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm == null) {
                    return;
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    NotificationChannel ch = new NotificationChannel(
                            NOTIF_CHANNEL_ID,
                            "Atualizações Craft",
                            NotificationManager.IMPORTANCE_DEFAULT
                    );
                    nm.createNotificationChannel(ch);
                }
                Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                        ? new Notification.Builder(this, NOTIF_CHANNEL_ID)
                        : new Notification.Builder(this);
                b.setContentTitle(title)
                        .setContentText(body)
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setAutoCancel(true);
                nm.notify(notifIdSeq.incrementAndGet(), b.build());
            } catch (Throwable t) {
                Log.w(TAG, "showNotification skipped", t);
            }
        });
    }

    public void openSharedFontsPicker() {
        runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            try {
                startActivityForResult(intent, REQ_SHARED_FONTS);
            } catch (Throwable t) {
                Log.w(TAG, "openSharedFontsPicker failed", t);
            }
        });
    }

    public void openInstallFontsPicker() {
        runOnUiThread(() -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivityForResult(intent, REQ_INSTALL_FONTS);
            } catch (Throwable t) {
                Log.w(TAG, "openInstallFontsPicker failed", t);
                Toast.makeText(this, "Não foi possível abrir o explorador de arquivos.", Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_INSTALL_FONTS && resultCode == Activity.RESULT_OK && data != null) {
            final List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) {
                        uris.add(u);
                    }
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            if (!uris.isEmpty()) {
                installFontUrisAsync(uris);
            }
            return;
        }
        if (requestCode == REQ_SHARED_FONTS && resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri treeUri = data.getData();
            int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            try {
                getContentResolver().takePersistableUriPermission(treeUri, flags);
            } catch (Throwable ignored) {
                try {
                    getContentResolver().takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Throwable ignored2) {
                }
            }
            SharedPreferences prefs = getSharedPreferences(PREFS_SHARED_FONTS, MODE_PRIVATE);
            prefs.edit().putString("tree_uri", treeUri.toString()).apply();
            Toast.makeText(this, "Pasta Compartilhada de Fontes vinculada!", Toast.LENGTH_SHORT).show();
            syncFontsToSharedFolder();
        }
    }

    private void installFontUrisAsync(final List<Uri> uris) {
        downloadExecutor.execute(() -> {
            File targetDir = new File(getFilesDir(), ".local/share/artcraft/fonts");
            if (!targetDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                targetDir.mkdirs();
            }
            ContentResolver cr = getContentResolver();
            int installed = 0;
            byte[] buf = new byte[16 * 1024];
            for (Uri uri : uris) {
                String name = queryDisplayName(cr, uri);
                if (name == null || name.isEmpty()) {
                    continue;
                }
                String low = name.toLowerCase(Locale.ROOT);
                if (low.endsWith(".zip")) {
                    try (InputStream raw = cr.openInputStream(uri);
                         ZipInputStream zin = raw != null ? new ZipInputStream(new BufferedInputStream(raw)) : null) {
                        if (zin != null) {
                            ZipEntry entry;
                            while ((entry = zin.getNextEntry()) != null) {
                                if (!entry.isDirectory()) {
                                    String entryName = new File(entry.getName()).getName();
                                    if (isSupportedFontName(entryName)) {
                                        File out = new File(targetDir, entryName.replaceAll("[^a-zA-Z0-9._-]", "_"));
                                        try (OutputStream os = new FileOutputStream(out)) {
                                            int n;
                                            while ((n = zin.read(buf)) > 0) {
                                                os.write(buf, 0, n);
                                            }
                                            installed++;
                                        }
                                    }
                                }
                                zin.closeEntry();
                            }
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Failed extracting font zip: " + name, t);
                    }
                } else if (isSupportedFontName(name)) {
                    File out = new File(targetDir, name.replaceAll("[^a-zA-Z0-9._-]", "_"));
                    try (InputStream in = cr.openInputStream(uri);
                         OutputStream os = new FileOutputStream(out)) {
                        if (in != null) {
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                os.write(buf, 0, n);
                            }
                            installed++;
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Failed copying font: " + name, t);
                    }
                }
            }
            final int count = installed;
            runOnUiThread(() -> {
                if (count > 0) {
                    Toast.makeText(
                            CraftLauncherActivity.this,
                            count + " fonte(s) instalada(s) para todos os apps Craft!",
                            Toast.LENGTH_LONG
                    ).show();
                } else {
                    Toast.makeText(
                            CraftLauncherActivity.this,
                            "Selecione arquivos .ttf, .otf, .ttc, .otc, .woff2 ou .zip com fontes.",
                            Toast.LENGTH_LONG
                    ).show();
                }
            });
            if (count > 0) {
                deliverLinksChanged();
                syncFontsToSharedFolder();
            }
        });
    }

    private static boolean isSupportedFontName(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        return low.endsWith(".ttf") || low.endsWith(".otf") || low.endsWith(".ttc")
                || low.endsWith(".otc") || low.endsWith(".woff2");
    }

    private static String queryDisplayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String s = c.getString(0);
                if (s != null && !s.isEmpty()) {
                    return s;
                }
            }
        } catch (Throwable ignored) {
        }
        String last = uri.getLastPathSegment();
        return last != null ? new File(last).getName() : null;
    }

    public void syncFontsToSharedFolder() {
        String saved = getSharedPreferences(PREFS_SHARED_FONTS, MODE_PRIVATE).getString("tree_uri", null);
        if (saved == null || saved.isEmpty()) {
            return;
        }
        if (!syncingFonts.compareAndSet(false, true)) {
            return;
        }
        final Uri treeUri = Uri.parse(saved);
        downloadExecutor.execute(() -> {
            try {
                List<File> localFonts = new ArrayList<>();
                collectFontFiles(new File(getFilesDir(), ".local/share/artcraft/fonts"), 0, localFonts);
                collectFontFiles(new File(getFilesDir(), ".local/share/fonts"), 0, localFonts);
                if (localFonts.isEmpty()) {
                    return;
                }
                ContentResolver cr = getContentResolver();
                String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
                Uri rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId);
                Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId);
                Set<String> existing = new HashSet<>();
                String[] proj = new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME};
                try (Cursor c = cr.query(childrenUri, proj, null, null, null)) {
                    if (c != null) {
                        while (c.moveToNext()) {
                            String name = c.getString(0);
                            if (name != null) {
                                existing.add(name);
                            }
                        }
                    }
                }
                for (File f : localFonts) {
                    String safeName = f.getName().replaceAll("[^a-zA-Z0-9._-]", "_");
                    if (existing.contains(safeName) || existing.contains(f.getName())) {
                        continue;
                    }
                    Uri created = DocumentsContract.createDocument(cr, rootDocUri, "application/octet-stream", safeName);
                    if (created == null) {
                        continue;
                    }
                    try (InputStream in = new FileInputStream(f);
                         OutputStream out = cr.openOutputStream(created)) {
                        if (out != null) {
                            byte[] buf = new byte[16 * 1024];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                out.write(buf, 0, n);
                            }
                            existing.add(safeName);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "syncFontsToSharedFolder failed", t);
            } finally {
                syncingFonts.set(false);
            }
        });
    }

    private static void collectFontFiles(File dir, int depth, List<File> out) {
        if (depth > 4 || dir == null || !dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                collectFontFiles(f, depth + 1, out);
            } else if (f.isFile()) {
                String low = f.getName().toLowerCase(Locale.ROOT);
                if (low.endsWith(".ttf") || low.endsWith(".otf") || low.endsWith(".ttc")
                        || low.endsWith(".otc") || low.endsWith(".woff2")) {
                    out.add(f);
                }
            }
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                    runOnUiThread(() -> {
                        try {
                            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_POST_NOTIFICATIONS);
                        } catch (Throwable ignored) {
                        }
                    });
                }
            } catch (Throwable ignored) {
            }
        }
    }

    public void startDownloadOnly(
            final String appId,
            final String urlStr,
            final String fileName,
            final String packageName,
            final boolean isDowngrade) {
        requestNotificationPermissionIfNeeded();
        Intent svc = new Intent(this, DownloadService.class);
        svc.setAction(DownloadService.ACTION_START);
        svc.putExtra(DownloadService.EXTRA_APP_ID, appId);
        svc.putExtra(DownloadService.EXTRA_URL, urlStr);
        svc.putExtra(DownloadService.EXTRA_FILE_NAME, fileName);
        svc.putExtra(DownloadService.EXTRA_PACKAGE_NAME, packageName);
        svc.putExtra(DownloadService.EXTRA_IS_DOWNGRADE, isDowngrade);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start DownloadService for " + appId, t);
            deliverJobFinished(appId, false, "Falha ao iniciar download em segundo plano: " + t.getMessage());
        }
    }

    public boolean hasDownloadedApk(final String appId, final String fileName) {
        return DownloadService.isApkReady(this, appId, fileName);
    }

    public boolean installDownloadedApk(
            final String appId,
            final String fileName,
            final String packageName,
            final boolean isDowngrade) {
        final File apkFile = DownloadService.apkFileFor(this, appId, fileName);
        if (!apkFile.exists() || apkFile.length() <= 1024L * 100L) {
            return false;
        }
        downloadExecutor.execute(() -> {
            if (isDowngrade && queryInstalledPackage(packageName) != null) {
                pendingInstalls.put(packageName, new PendingInstall(appId, packageName, apkFile, true));
                runOnUiThread(() -> {
                    Toast.makeText(
                            CraftLauncherActivity.this,
                            "Desinstale a versão atual para voltar à versão escolhida.",
                            Toast.LENGTH_LONG
                    ).show();
                    uninstallPackage(packageName);
                });
                return;
            }
            proceedToInstall(appId, packageName, apkFile);
        });
        return true;
    }

    public void cancelDownload(String appId) {
        Intent svc = new Intent(this, DownloadService.class);
        svc.setAction(DownloadService.ACTION_CANCEL);
        svc.putExtra(DownloadService.EXTRA_APP_ID, appId);
        try {
            startService(svc);
        } catch (Throwable ignored) {
        }
    }

    private void proceedToInstall(String appId, String packageName, File apkFile) {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            pendingInstalls.put(packageName, new PendingInstall(appId, packageName, apkFile, false));
            runOnUiThread(() -> {
                Toast.makeText(
                        CraftLauncherActivity.this,
                        "Ative 'Permitir desta fonte' para instalar os aplicativos Craft.",
                        Toast.LENGTH_LONG
                ).show();
                try {
                    Intent permIntent = new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + getPackageName())
                    );
                    permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(permIntent);
                } catch (Throwable t) {
                    Log.e(TAG, "Failed to open unknown app sources settings", t);
                    pendingInstalls.remove(packageName);
                    nativeOnJobFinished(appId, false, "Permita a instalação de fontes desconhecidas nas Configurações.");
                }
            });
            return;
        }
        installApkWithPackageInstaller(appId, apkFile);
    }

    private void resumePendingInstallsIfReady() {
        if (pendingInstalls.isEmpty()) {
            return;
        }
        List<PendingInstall> ready = new ArrayList<>();
        for (Map.Entry<String, PendingInstall> entry : pendingInstalls.entrySet()) {
            PendingInstall p = entry.getValue();
            if (!p.apkFile.exists()) {
                pendingInstalls.remove(entry.getKey());
                continue;
            }
            if (p.waitingUninstall) {
                if (queryInstalledPackage(p.packageName) == null) {
                    pendingInstalls.remove(entry.getKey());
                    ready.add(p);
                }
            } else {
                if (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls()) {
                    pendingInstalls.remove(entry.getKey());
                    ready.add(p);
                }
            }
        }
        for (PendingInstall p : ready) {
            downloadExecutor.execute(() -> proceedToInstall(p.appId, p.packageName, p.apkFile));
        }
    }

    private void installApkWithPackageInstaller(String appId, File apkFile) {
        nativeOnInstallPhase(appId);
        PackageInstaller.Session session = null;
        try {
            PackageInstaller installer = getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setSize(apkFile.length());
            int sessionId = installer.createSession(params);
            session = installer.openSession(sessionId);

            try (InputStream in = new BufferedInputStream(new FileInputStream(apkFile), 512 * 1024);
                 OutputStream out = session.openWrite("base.apk", 0, apkFile.length())) {
                byte[] buf = new byte[512 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    out.write(buf, 0, n);
                }
                session.fsync(out);
            }

            Intent callbackIntent = new Intent(ACTION_INSTALL_RESULT);
            callbackIntent.setPackage(getPackageName());
            callbackIntent.putExtra(EXTRA_APP_ID, appId);
            callbackIntent.putExtra(EXTRA_APK_PATH, apkFile.getAbsolutePath());

            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) {
                flags |= PendingIntent.FLAG_MUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(
                    this,
                    pendingRequestSeq.incrementAndGet(),
                    callbackIntent,
                    flags
            );
            session.commit(pi.getIntentSender());
        } catch (Throwable t) {
            Log.e(TAG, "PackageInstaller commit failed for " + appId, t);
            if (session != null) {
                try {
                    session.abandon();
                } catch (Throwable ignored) {
                }
            }
            nativeOnJobFinished(appId, false, "Falha ao iniciar instalador: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
        } finally {
            if (session != null) {
                try {
                    session.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public boolean launchPackage(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return false;
        }
        try {
            Intent intent = getPackageManager().getLaunchIntentForPackage(packageName);
            if (intent == null) {
                return false;
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "launchPackage failed for " + packageName, t);
            return false;
        }
    }

    public void uninstallPackage(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            return;
        }
        runOnUiThread(() -> {
            try {
                Intent intent = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + packageName));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Throwable t) {
                Log.e(TAG, "uninstallPackage failed for " + packageName, t);
            }
        });
    }

    public void setSoftKeyboardVisible(final boolean visible) {
        runOnUiThread(() -> {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm == null) {
                return;
            }
            View target = imeBridgeView != null ? imeBridgeView : getWindow().getDecorView();
            if (visible) {
                target.setFocusable(true);
                target.setFocusableInTouchMode(true);
                target.requestFocus();
                target.post(() -> {
                    target.requestFocus();
                    if (Build.VERSION.SDK_INT >= 30) {
                        WindowInsetsController wic = getWindow().getInsetsController();
                        if (wic != null) {
                            wic.show(WindowInsets.Type.ime());
                        }
                    }
                    imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT);
                });
            } else {
                if (Build.VERSION.SDK_INT >= 30) {
                    WindowInsetsController wic = getWindow().getInsetsController();
                    if (wic != null) {
                        wic.hide(WindowInsets.Type.ime());
                    }
                }
                imm.hideSoftInputFromWindow(target.getWindowToken(), 0);
            }
        });
    }

    public void openExternalUrl(final String url) {
        if (url == null || url.isEmpty()) {
            return;
        }
        runOnUiThread(() -> {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Throwable t) {
                Log.e(TAG, "openExternalUrl failed: " + url, t);
            }
        });
    }

    private static HttpURLConnection openFollowingRedirects(String urlStr, String accept, String etag, String acceptEncoding) throws IOException {
        String current = urlStr;
        for (int i = 0; i < MAX_REDIRECTS; i++) {
            URL url = new URL(current);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(60_000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "CraftLauncher-Android");
            if (accept != null) {
                conn.setRequestProperty("Accept", accept);
            }
            if (acceptEncoding != null) {
                conn.setRequestProperty("Accept-Encoding", acceptEncoding);
            }
            if (etag != null && !etag.isEmpty() && i == 0) {
                conn.setRequestProperty("If-None-Match", etag);
            }
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect without Location header");
                }
                current = new URL(url, loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many HTTP redirects");
    }

    private static String readAllUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
