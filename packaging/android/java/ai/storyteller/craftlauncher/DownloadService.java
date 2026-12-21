package ai.storyteller.craftlauncher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Foreground service that downloads APKs in the background (even when the user leaves the app
 * or locks the screen) using 6 parallel HTTP Range streams, keeping a WakeLock + WifiLock until
 * the last download finishes. Does NOT auto-launch PackageInstaller; marks the APK as ready so
 * the user installs it whenever they return to CraftLauncher.
 */
public class DownloadService extends Service {
    private static final String TAG = "CraftDownloadSvc";
    static final String PREFS_READY_APKS = "craft_ready_apks";
    private static final String CHANNEL_PROGRESS = "craft_downloads_progress";
    private static final String CHANNEL_READY = "craft_downloads_ready";
    private static final int FG_NOTIF_ID = 7001;
    private static final int MAX_REDIRECTS = 6;

    static final String ACTION_START = "ai.storyteller.craftlauncher.DOWNLOAD_START";
    static final String ACTION_CANCEL = "ai.storyteller.craftlauncher.DOWNLOAD_CANCEL";
    static final String EXTRA_APP_ID = "app_id";
    static final String EXTRA_URL = "url";
    static final String EXTRA_FILE_NAME = "file_name";
    static final String EXTRA_PACKAGE_NAME = "package_name";
    static final String EXTRA_IS_DOWNGRADE = "is_downgrade";

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final ConcurrentHashMap<String, AtomicBoolean> activeCancels = new ConcurrentHashMap<>();
    private final AtomicInteger readyNotifSeq = new AtomicInteger(7200);
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    static File apkFileFor(Context ctx, String appId, String fileName) {
        String safeApp = appId.replaceAll("[^A-Za-z0-9._-]", "_");
        String safeName = fileName.replaceAll("[^A-Za-z0-9._-]", "_");
        File dir = new File(ctx.getFilesDir(), "apks/" + safeApp);
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return new File(dir, safeName);
    }

    static boolean isApkReady(Context ctx, String appId, String fileName) {
        if (appId == null || fileName == null || fileName.isEmpty()) {
            return false;
        }
        File f = apkFileFor(ctx, appId, fileName);
        return f.exists() && f.length() > 1024L * 100L;
    }

    static void clearReadyApk(Context ctx, String appId, String apkPath) {
        if (apkPath != null) {
            File f = new File(apkPath);
            if (f.exists()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        if (appId != null) {
            ctx.getSharedPreferences(PREFS_READY_APKS, MODE_PRIVATE).edit().remove(appId).apply();
        }
    }

    private static void saveReadyApk(Context ctx, String appId, String fileName, String packageName, boolean isDowngrade) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_READY_APKS, MODE_PRIVATE);
        prefs.edit().putString(appId, fileName + "|" + packageName + "|" + (isDowngrade ? "1" : "0")).apply();
    }

    private static String displayName(String appId) {
        if ("effectcraft".equals(appId)) {
            return "EffectCraft";
        }
        if ("filmcraft".equals(appId)) {
            return "FilmCraft";
        }
        if ("vectorcraft".equals(appId)) {
            return "VectorCraft";
        }
        if ("photocraft".equals(appId)) {
            return "PhotoCraft";
        }
        if ("artcraft-launcher".equals(appId)) {
            return "CraftLauncher";
        }
        return appId;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannels();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) {
            stopIfIdle();
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        String appId = intent.getStringExtra(EXTRA_APP_ID);
        if (ACTION_CANCEL.equals(action)) {
            if (appId != null) {
                AtomicBoolean flag = activeCancels.get(appId);
                if (flag != null) {
                    flag.set(true);
                }
            } else {
                for (AtomicBoolean flag : activeCancels.values()) {
                    flag.set(true);
                }
            }
            stopIfIdle();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action) && appId != null) {
            final String url = intent.getStringExtra(EXTRA_URL);
            final String fileName = intent.getStringExtra(EXTRA_FILE_NAME);
            final String packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME);
            final boolean isDowngrade = intent.getBooleanExtra(EXTRA_IS_DOWNGRADE, false);
            if (url == null || fileName == null || packageName == null) {
                stopIfIdle();
                return START_NOT_STICKY;
            }
            // Cancel any previous download for the same appId
            AtomicBoolean prev = activeCancels.remove(appId);
            if (prev != null) {
                prev.set(true);
            }
            AtomicBoolean cancelled = new AtomicBoolean(false);
            activeCancels.put(appId, cancelled);

            acquireLocks();
            promoteForeground(displayName(appId), "Preparando download...", 0, true);
            executor.execute(() -> runDownload(appId, url, fileName, packageName, isDowngrade, cancelled));
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        Log.w(TAG, "dataSync foreground service timeout reached; stopping cleanly.");
        for (AtomicBoolean flag : activeCancels.values()) {
            flag.set(true);
        }
        releaseLocks();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf(startId);
    }

    @Override
    public void onDestroy() {
        for (AtomicBoolean flag : activeCancels.values()) {
            flag.set(true);
        }
        releaseLocks();
        executor.shutdownNow();
        super.onDestroy();
    }

    private void runDownload(
            final String appId,
            final String urlStr,
            final String fileName,
            final String packageName,
            final boolean isDowngrade,
            final AtomicBoolean cancelled) {
        final String label = displayName(appId);
        File finalFile = apkFileFor(this, appId, fileName);
        File partFile = new File(finalFile.getParentFile(), finalFile.getName() + ".part");
        HttpURLConnection conn = null;
        try {
            conn = openFollowingRedirects(urlStr, "application/octet-stream", "identity");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                CraftLauncherActivity.deliverJobFinished(appId, false, "Falha ao baixar APK (HTTP " + code + ").");
                return;
            }
            final String finalUrl = conn.getURL().toString();
            long total = conn.getContentLengthLong();
            if (total < 0) {
                total = 0;
            }
            String acceptRanges = conn.getHeaderField("Accept-Ranges");
            boolean supportsRange = total >= (4L * 1024L * 1024L)
                    && acceptRanges != null
                    && acceptRanges.toLowerCase(Locale.ROOT).contains("bytes");

            CraftLauncherActivity.deliverDownloadProgress(appId, 0, total);
            updateProgressNotif(label, 0, total);

            boolean parallelOk = false;
            if (supportsRange) {
                conn.disconnect();
                conn = null;
                parallelOk = downloadParallelRanges(appId, label, finalUrl, total, partFile, cancelled);
            }

            if (!parallelOk) {
                if (cancelled.get()) {
                    deleteQuietly(partFile);
                    CraftLauncherActivity.deliverJobFinished(appId, false, "cancelled");
                    return;
                }
                if (conn == null) {
                    conn = openFollowingRedirects(finalUrl, "application/octet-stream", "identity");
                    int retryCode = conn.getResponseCode();
                    if (retryCode < 200 || retryCode >= 300) {
                        CraftLauncherActivity.deliverJobFinished(appId, false, "Falha ao baixar APK (HTTP " + retryCode + ").");
                        return;
                    }
                }
                long done = 0L;
                long lastEmit = System.currentTimeMillis();
                byte[] buf = new byte[256 * 1024];
                try (InputStream in = new BufferedInputStream(conn.getInputStream(), 256 * 1024);
                     OutputStream out = new BufferedOutputStream(new FileOutputStream(partFile), 512 * 1024)) {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        if (cancelled.get()) {
                            deleteQuietly(partFile);
                            CraftLauncherActivity.deliverJobFinished(appId, false, "cancelled");
                            return;
                        }
                        out.write(buf, 0, n);
                        done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastEmit >= 200) {
                            CraftLauncherActivity.deliverDownloadProgress(appId, done, total);
                            updateProgressNotif(label, done, total);
                            lastEmit = now;
                        }
                    }
                    out.flush();
                }
                CraftLauncherActivity.deliverDownloadProgress(appId, done, total > 0 ? total : done);
            }

            if (cancelled.get()) {
                deleteQuietly(partFile);
                CraftLauncherActivity.deliverJobFinished(appId, false, "cancelled");
                return;
            }

            if (finalFile.exists()) {
                deleteQuietly(finalFile);
            }
            if (!partFile.renameTo(finalFile)) {
                throw new IOException("Não foi possível finalizar o arquivo APK baixado.");
            }

            saveReadyApk(this, appId, fileName, packageName, isDowngrade);
            showReadyNotif(label);
            CraftLauncherActivity.deliverDownloadReady(appId, label);
        } catch (Throwable t) {
            Log.e(TAG, "Download failed for " + appId, t);
            deleteQuietly(partFile);
            CraftLauncherActivity.deliverJobFinished(
                    appId,
                    false,
                    "Erro ao baixar: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName())
            );
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
            activeCancels.remove(appId, cancelled);
            stopIfIdle();
        }
    }

    private boolean downloadParallelRanges(
            final String appId,
            final String label,
            final String finalUrl,
            final long total,
            final File targetFile,
            final AtomicBoolean cancelled) {
        final int chunks = 6;
        final long chunkSize = (total + chunks - 1) / chunks;
        final AtomicLong doneBytes = new AtomicLong(0L);
        final AtomicLong lastEmitMs = new AtomicLong(System.currentTimeMillis());
        final AtomicReference<Throwable> firstError = new AtomicReference<>(null);
        final CountDownLatch latch = new CountDownLatch(chunks);

        try (RandomAccessFile raf = new RandomAccessFile(targetFile, "rw");
             FileChannel channel = raf.getChannel()) {
            raf.setLength(total);

            for (int i = 0; i < chunks; i++) {
                final long start = i * chunkSize;
                final long end = Math.min(total - 1, start + chunkSize - 1);
                if (start > end) {
                    latch.countDown();
                    continue;
                }
                executor.execute(() -> {
                    HttpURLConnection c = null;
                    try {
                        URL u = new URL(finalUrl);
                        c = (HttpURLConnection) u.openConnection();
                        c.setInstanceFollowRedirects(true);
                        c.setConnectTimeout(15_000);
                        c.setReadTimeout(60_000);
                        c.setRequestMethod("GET");
                        c.setRequestProperty("User-Agent", "CraftLauncher-Android");
                        c.setRequestProperty("Accept", "application/octet-stream");
                        c.setRequestProperty("Accept-Encoding", "identity");
                        c.setRequestProperty("Range", "bytes=" + start + "-" + end);
                        int code = c.getResponseCode();
                        if (code != HttpURLConnection.HTTP_PARTIAL) {
                            throw new IOException("Expected HTTP 206 Partial Content, got " + code);
                        }
                        byte[] buf = new byte[256 * 1024];
                        long pos = start;
                        try (InputStream in = new BufferedInputStream(c.getInputStream(), 256 * 1024)) {
                            int n;
                            while ((n = in.read(buf)) >= 0) {
                                if (cancelled.get() || firstError.get() != null) {
                                    return;
                                }
                                ByteBuffer bb = ByteBuffer.wrap(buf, 0, n);
                                while (bb.hasRemaining()) {
                                    pos += channel.write(bb, pos);
                                }
                                long done = doneBytes.addAndGet(n);
                                long now = System.currentTimeMillis();
                                long prev = lastEmitMs.get();
                                if (now - prev >= 200 && lastEmitMs.compareAndSet(prev, now)) {
                                    CraftLauncherActivity.deliverDownloadProgress(appId, done, total);
                                    updateProgressNotif(label, done, total);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        firstError.compareAndSet(null, t);
                    } finally {
                        if (c != null) {
                            c.disconnect();
                        }
                        latch.countDown();
                    }
                });
            }

            latch.await();
            channel.force(false);
        } catch (Throwable t) {
            firstError.compareAndSet(null, t);
        }

        if (cancelled.get() || firstError.get() != null) {
            return false;
        }
        CraftLauncherActivity.deliverDownloadProgress(appId, total, total);
        return true;
    }

    private void ensureChannels() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        NotificationChannel progressCh = new NotificationChannel(
                CHANNEL_PROGRESS,
                "Downloads em segundo plano",
                NotificationManager.IMPORTANCE_LOW
        );
        progressCh.setShowBadge(false);
        nm.createNotificationChannel(progressCh);

        NotificationChannel readyCh = new NotificationChannel(
                CHANNEL_READY,
                "Downloads prontos para instalar",
                NotificationManager.IMPORTANCE_DEFAULT
        );
        nm.createNotificationChannel(readyCh);
    }

    private PendingIntent openLauncherPendingIntent() {
        Intent open = new Intent(this, CraftLauncherActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getActivity(this, 700, open, flags);
    }

    private PendingIntent cancelAllPendingIntent() {
        Intent cancel = new Intent(this, DownloadService.class);
        cancel.setAction(ACTION_CANCEL);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getService(this, 701, cancel, flags);
    }

    private Notification buildProgressNotification(String label, String text, int pct, boolean indeterminate) {
        Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                ? new Notification.Builder(this, CHANNEL_PROGRESS)
                : new Notification.Builder(this);
        b.setContentTitle("Baixando " + label)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, pct, indeterminate)
                .setContentIntent(openLauncherPendingIntent());
        if (Build.VERSION.SDK_INT >= 20) {
            Notification.Action cancelAction = new Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Cancelar",
                    cancelAllPendingIntent()
            ).build();
            b.addAction(cancelAction);
        }
        return b.build();
    }

    private void promoteForeground(String label, String text, int pct, boolean indeterminate) {
        Notification notif = buildProgressNotification(label, text, pct, indeterminate);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(FG_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(FG_NOTIF_ID, notif);
        }
    }

    private void updateProgressNotif(String label, long done, long total) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            boolean indeterminate = total <= 0;
            int pct = indeterminate ? 0 : (int) Math.min(100L, (done * 100L) / total);
            double doneMb = done / (1024.0 * 1024.0);
            String text = indeterminate
                    ? String.format(Locale.getDefault(), "%.1f MB baixados", doneMb)
                    : String.format(Locale.getDefault(), "%d%% (%.1f / %.1f MB)", pct, doneMb, total / (1024.0 * 1024.0));
            nm.notify(FG_NOTIF_ID, buildProgressNotification(label, text, pct, indeterminate));
        } catch (Throwable ignored) {
        }
    }

    private void showReadyNotif(String label) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                    ? new Notification.Builder(this, CHANNEL_READY)
                    : new Notification.Builder(this);
            b.setContentTitle(label + " baixado")
                    .setContentText("Abra o CraftLauncher e toque em Instalar para concluir.")
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setAutoCancel(true)
                    .setContentIntent(openLauncherPendingIntent());
            nm.notify(readyNotifSeq.incrementAndGet(), b.build());
        } catch (Throwable ignored) {
        }
    }

    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CraftLauncher:DownloadWakeLock");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire(30L * 60L * 1000L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "WakeLock unavailable", t);
        }
        try {
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    int mode = (Build.VERSION.SDK_INT >= 29)
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "CraftLauncher:DownloadWifiLock");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "WifiLock unavailable", t);
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    private void stopIfIdle() {
        if (activeCancels.isEmpty()) {
            releaseLocks();
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                @SuppressWarnings("deprecation")
                boolean legacy = true;
                stopForeground(legacy);
            }
            stopSelf();
        }
    }

    private static void deleteQuietly(File f) {
        if (f != null && f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static HttpURLConnection openFollowingRedirects(String urlStr, String accept, String acceptEncoding) throws IOException {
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
}
