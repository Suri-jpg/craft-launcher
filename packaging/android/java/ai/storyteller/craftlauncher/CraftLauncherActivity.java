package ai.storyteller.craftlauncher;

import android.app.NativeActivity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public class CraftLauncherActivity extends NativeActivity {
    private static final String TAG = "CraftLauncher";
    private static final String ACTION_INSTALL_RESULT = "ai.storyteller.craftlauncher.INSTALL_RESULT";
    private static final String EXTRA_APP_ID = "craft_app_id";
    private static final String EXTRA_APK_PATH = "craft_apk_path";
    private static final int MAX_REDIRECTS = 6;

    static {
        System.loadLibrary("craft_launcher_android");
    }

    private static native void nativeRegisterActivity(CraftLauncherActivity activity);
    private static native void nativeOnSafeAreaInsets(int left, int top, int right, int bottom);
    private static native void nativeOnResume();
    private static native void nativeOnDownloadProgress(String appId, long done, long total);
    private static native void nativeOnInstallPhase(String appId);
    private static native void nativeOnJobFinished(String appId, boolean ok, String message);

    private final ExecutorService downloadExecutor = Executors.newCachedThreadPool();
    private final ConcurrentHashMap<String, AtomicBoolean> cancelledDownloads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingInstall> pendingInstalls = new ConcurrentHashMap<>();
    private final AtomicInteger pendingRequestSeq = new AtomicInteger(1000);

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

            if (apkPath != null) {
                File f = new File(apkPath);
                if (f.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }

            if (appId == null) {
                return;
            }
            if (status == PackageInstaller.STATUS_SUCCESS) {
                nativeOnJobFinished(appId, true, "");
                nativeOnResume();
            } else if (status == PackageInstaller.STATUS_FAILURE_ABORTED) {
                nativeOnJobFinished(appId, false, "Instalação cancelada.");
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
        super.onCreate(savedInstanceState);
        nativeRegisterActivity(this);
        registerInstallReceiver();
        installWindowInsetsListener();
        ensureImeBridgeView();
    }

    @Override
    protected void onResume() {
        super.onResume();
        nativeRegisterActivity(this);
        nativeOnResume();
        resumePendingInstallsIfReady();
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

    public String httpGetString(String urlStr) {
        HttpURLConnection conn = null;
        try {
            conn = openFollowingRedirects(urlStr, "application/vnd.github+json");
            int code = conn.getResponseCode();
            InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            String body = stream != null ? readAllUtf8(stream) : "";
            if (code < 200 || code >= 300) {
                return "ERR:GitHub HTTP " + code;
            }
            return body;
        } catch (Throwable t) {
            return "ERR:" + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    public void startDownloadAndInstall(
            final String appId,
            final String urlStr,
            final String fileName,
            final String packageName,
            final boolean isDowngrade) {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        cancelledDownloads.put(appId, cancelled);

        downloadExecutor.execute(() -> {
            File apkDir = new File(getCacheDir(), "apks");
            if (!apkDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                apkDir.mkdirs();
            }
            String safeName = fileName.replaceAll("[^A-Za-z0-9._-]", "_");
            File apkFile = new File(apkDir, safeName);
            HttpURLConnection conn = null;
            try {
                conn = openFollowingRedirects(urlStr, "application/octet-stream");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    nativeOnJobFinished(appId, false, "Falha ao baixar APK (HTTP " + code + ").");
                    return;
                }
                long total = conn.getContentLengthLong();
                if (total < 0) {
                    total = 0;
                }
                nativeOnDownloadProgress(appId, 0, total);

                long done = 0;
                long lastEmit = System.currentTimeMillis();
                byte[] buf = new byte[32 * 1024];
                try (InputStream in = conn.getInputStream();
                     FileOutputStream out = new FileOutputStream(apkFile)) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (cancelled.get()) {
                            //noinspection ResultOfMethodCallIgnored
                            apkFile.delete();
                            nativeOnJobFinished(appId, false, "Download cancelado.");
                            return;
                        }
                        out.write(buf, 0, n);
                        done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastEmit >= 150) {
                            nativeOnDownloadProgress(appId, done, total);
                            lastEmit = now;
                        }
                    }
                    out.flush();
                }
                nativeOnDownloadProgress(appId, done, total > 0 ? total : done);

                if (cancelled.get()) {
                    //noinspection ResultOfMethodCallIgnored
                    apkFile.delete();
                    nativeOnJobFinished(appId, false, "Download cancelado.");
                    return;
                }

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
            } catch (Throwable t) {
                Log.e(TAG, "Download/install failed for " + appId, t);
                if (apkFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    apkFile.delete();
                }
                nativeOnJobFinished(appId, false, "Erro ao baixar: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            } finally {
                cancelledDownloads.remove(appId);
                if (conn != null) {
                    conn.disconnect();
                }
            }
        });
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

            try (InputStream in = new FileInputStream(apkFile);
                 OutputStream out = session.openWrite("base.apk", 0, apkFile.length())) {
                byte[] buf = new byte[64 * 1024];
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

    public void cancelDownload(String appId) {
        AtomicBoolean flag = cancelledDownloads.get(appId);
        if (flag != null) {
            flag.set(true);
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
                imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT);
            } else {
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

    private static HttpURLConnection openFollowingRedirects(String urlStr, String accept) throws IOException {
        String current = urlStr;
        for (int i = 0; i < MAX_REDIRECTS; i++) {
            URL url = new URL(current);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15_000);
            conn.setReadTimeout(30_000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "CraftLauncher-Android");
            if (accept != null) {
                conn.setRequestProperty("Accept", accept);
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
