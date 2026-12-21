package ai.storyteller.craftlauncher;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Signature-protected Craft Link v1 ContentProvider hosted inside CraftLauncher.
 *
 * Serves as the persistent asset vault & discovery broker for all 4 Craft apps
 * (EffectCraft, FilmCraft, VectorCraft, PhotoCraft) signed with the same keystore:
 *   - /links                            (JSON registry of active craft:// links)
 *   - /files/links/<linkId>/<fileName>  (read/write linked projects & rendered results)
 *   - /fonts                            (Cursor listing all fonts installed in CraftLauncher)
 *   - /files/fonts/<fileName>           (read-only font stream; zero SAF setup needed!)
 *   - /peers                            (live loopback craft-ipc peers for Split-Screen/DeX)
 */
public class CraftLinkProvider extends ContentProvider {
    private static final String TAG = "CraftLinkProvider";
    public static final String AUTHORITY = "ai.storyteller.craftlink.provider";
    public static final String PERMISSION_ACCESS = "ai.storyteller.craftlink.permission.ACCESS";
    public static final String ACTION_ASSET_UPDATED = "ai.storyteller.craftlink.ACTION_ASSET_UPDATED";

    private static final Object LOCK = new Object();

    private static File linkRoot(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "craft_link");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    private static File linksJsonFile(Context ctx) {
        return new File(linkRoot(ctx), "links.json");
    }

    private static File peersJsonFile(Context ctx) {
        return new File(linkRoot(ctx), "peers.json");
    }

    private static String safeSegment(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String cleaned = raw.replaceAll("[^A-Za-z0-9._-]", "_");
        if (cleaned.contains("..")) {
            return "";
        }
        return cleaned;
    }

    private static JSONArray readJsonArray(File f) {
        if (!f.exists()) {
            return new JSONArray();
        }
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            String s = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return s.trim().isEmpty() ? new JSONArray() : new JSONArray(s);
        } catch (Throwable t) {
            Log.w(TAG, "readJsonArray failed: " + f, t);
            return new JSONArray();
        }
    }

    private static void writeJsonArray(File f, JSONArray arr) {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(arr.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            Log.e(TAG, "writeJsonArray failed: " + f, e);
            return;
        }
        if (f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(f);
    }

    static String readLinksJson(Context ctx) {
        synchronized (LOCK) {
            return readJsonArray(linksJsonFile(ctx)).toString();
        }
    }

    static String readPeersJson(Context ctx) {
        synchronized (LOCK) {
            JSONArray arr = readJsonArray(peersJsonFile(ctx));
            JSONArray live = new JSONArray();
            long cutoff = System.currentTimeMillis() - (2L * 60_000L);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && o.optLong("updated_ms", 0L) >= cutoff) {
                    live.put(o);
                }
            }
            return live.toString();
        }
    }

    static boolean deleteLinkById(Context ctx, String linkId) {
        String safe = safeSegment(linkId);
        if (safe.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            JSONArray arr = readJsonArray(linksJsonFile(ctx));
            JSONArray next = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && safe.equals(o.optString("link_id"))) {
                    removed = true;
                } else if (o != null) {
                    next.put(o);
                }
            }
            if (removed) {
                writeJsonArray(linksJsonFile(ctx), next);
                File dir = new File(linkRoot(ctx), "links/" + safe);
                deleteRecursive(dir);
            }
            return removed;
        }
    }

    static int countLocalFonts(Context ctx) {
        return collectFonts(ctx).size();
    }

    private static List<File> collectFonts(Context ctx) {
        List<File> out = new ArrayList<>();
        collectFontsDir(new File(ctx.getFilesDir(), ".local/share/artcraft/fonts"), 0, out);
        collectFontsDir(new File(ctx.getFilesDir(), ".local/share/fonts"), 0, out);
        return out;
    }

    private static void collectFontsDir(File dir, int depth, List<File> out) {
        if (depth > 4 || dir == null || !dir.isDirectory()) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File f : files) {
            if (f.isDirectory()) {
                collectFontsDir(f, depth + 1, out);
            } else if (f.isFile()) {
                String low = f.getName().toLowerCase(Locale.ROOT);
                if (low.endsWith(".ttf") || low.endsWith(".otf") || low.endsWith(".ttc")
                        || low.endsWith(".otc") || low.endsWith(".woff2")) {
                    out.add(f);
                }
            }
        }
    }

    private static File findFontByName(Context ctx, String safeName) {
        for (File f : collectFonts(ctx)) {
            if (safeSegment(f.getName()).equals(safeName) || f.getName().equals(safeName)) {
                return f;
            }
        }
        return null;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursive(c);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String sha256Hex(File f) {
        if (f == null || !f.exists() || !f.isFile()) {
            return "";
        }
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[32 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b));
            }
            return "sha256:" + sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
        if (ctx != null) {
            linkRoot(ctx);
        }
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        Context ctx = getContext();
        if (ctx == null || uri == null) {
            return null;
        }
        List<String> segs = uri.getPathSegments();
        if (segs.isEmpty()) {
            return null;
        }
        String first = segs.get(0);
        if ("fonts".equals(first)) {
            MatrixCursor cursor = new MatrixCursor(new String[]{"name", "size", "uri", "mtime"});
            for (File f : collectFonts(ctx)) {
                String safe = safeSegment(f.getName());
                if (safe.isEmpty()) {
                    continue;
                }
                String fileUri = "content://" + AUTHORITY + "/files/fonts/" + safe;
                cursor.addRow(new Object[]{safe, f.length(), fileUri, f.lastModified()});
            }
            return cursor;
        }
        if ("links".equals(first)) {
            MatrixCursor cursor = new MatrixCursor(new String[]{"json"});
            cursor.addRow(new Object[]{readLinksJson(ctx)});
            return cursor;
        }
        if ("peers".equals(first)) {
            MatrixCursor cursor = new MatrixCursor(new String[]{"json"});
            cursor.addRow(new Object[]{readPeersJson(ctx)});
            return cursor;
        }
        return null;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = getContext();
        Bundle out = new Bundle();
        if (ctx == null || method == null) {
            return out;
        }
        if ("listLinks".equals(method)) {
            out.putString("json", readLinksJson(ctx));
            return out;
        }
        if ("listPeers".equals(method)) {
            out.putString("json", readPeersJson(ctx));
            return out;
        }
        if ("deleteLink".equals(method)) {
            String linkId = extras != null ? extras.getString("link_id") : arg;
            out.putBoolean("ok", deleteLinkById(ctx, linkId));
            return out;
        }
        if ("upsertLink".equals(method) && extras != null) {
            String linkId = safeSegment(extras.getString("link_id"));
            String moniker = extras.getString("moniker", "");
            String sourceApp = extras.getString("source_app", "");
            String targetApp = extras.getString("target_app", "");
            String fileName = safeSegment(extras.getString("file_name"));
            String docName = extras.getString("doc_name", fileName);
            String format = extras.getString("format", "file");
            boolean broadcast = extras.getBoolean("broadcast", true);
            if (linkId.isEmpty() || fileName.isEmpty()) {
                out.putBoolean("ok", false);
                return out;
            }
            File linkedFile = new File(linkRoot(ctx), "links/" + linkId + "/" + fileName);
            String hash = sha256Hex(linkedFile);
            long size = linkedFile.exists() ? linkedFile.length() : 0L;
            long now = System.currentTimeMillis();
            long epoch = 1L;

            synchronized (LOCK) {
                JSONArray arr = readJsonArray(linksJsonFile(ctx));
                JSONObject updated = null;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && linkId.equals(o.optString("link_id"))) {
                        epoch = o.optLong("epoch", 0L) + 1L;
                        updated = o;
                        break;
                    }
                }
                try {
                    if (updated == null) {
                        updated = new JSONObject();
                        arr.put(updated);
                    }
                    updated.put("link_id", linkId);
                    updated.put("moniker", moniker);
                    updated.put("source_app", sourceApp);
                    updated.put("target_app", targetApp);
                    updated.put("file_name", fileName);
                    updated.put("doc_name", docName);
                    updated.put("format", format);
                    updated.put("epoch", epoch);
                    updated.put("sha256", hash);
                    updated.put("size", size);
                    updated.put("updated_ms", now);
                    updated.put("file_uri", "content://" + AUTHORITY + "/files/links/" + linkId + "/" + fileName);
                    writeJsonArray(linksJsonFile(ctx), arr);
                } catch (Throwable t) {
                    Log.e(TAG, "upsertLink failed", t);
                    out.putBoolean("ok", false);
                    return out;
                }
            }

            if (broadcast) {
                Intent intent = new Intent(ACTION_ASSET_UPDATED);
                intent.putExtra("link_id", linkId);
                intent.putExtra("moniker", moniker);
                intent.putExtra("source_app", sourceApp);
                intent.putExtra("target_app", targetApp);
                intent.putExtra("file_name", fileName);
                intent.putExtra("doc_name", docName);
                intent.putExtra("epoch", epoch);
                intent.putExtra("sha256", hash);
                ctx.sendBroadcast(intent, PERMISSION_ACCESS);
            }
            CraftLauncherActivity.deliverLinksChanged();
            out.putBoolean("ok", true);
            out.putLong("epoch", epoch);
            out.putString("sha256", hash);
            return out;
        }
        if ("registerPeer".equals(method) && extras != null) {
            String app = safeSegment(extras.getString("app"));
            int port = extras.getInt("port", 0);
            String token = extras.getString("token", "");
            if (app.isEmpty() || port <= 0) {
                out.putBoolean("ok", false);
                return out;
            }
            long now = System.currentTimeMillis();
            synchronized (LOCK) {
                JSONArray arr = readJsonArray(peersJsonFile(ctx));
                JSONArray next = new JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null && !app.equals(o.optString("app"))) {
                        next.put(o);
                    }
                }
                try {
                    JSONObject peer = new JSONObject();
                    peer.put("app", app);
                    peer.put("port", port);
                    peer.put("token", token);
                    peer.put("updated_ms", now);
                    next.put(peer);
                    writeJsonArray(peersJsonFile(ctx), next);
                } catch (Throwable t) {
                    out.putBoolean("ok", false);
                    return out;
                }
            }
            CraftLauncherActivity.deliverLinksChanged();
            out.putBoolean("ok", true);
            return out;
        }
        if ("unregisterPeer".equals(method) && extras != null) {
            String app = safeSegment(extras.getString("app"));
            int port = extras.getInt("port", 0);
            if (app.isEmpty()) {
                out.putBoolean("ok", false);
                return out;
            }
            synchronized (LOCK) {
                JSONArray arr = readJsonArray(peersJsonFile(ctx));
                JSONArray next = new JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) {
                        continue;
                    }
                    boolean sameApp = app.equals(o.optString("app"));
                    boolean samePort = port <= 0 || port == o.optInt("port", 0);
                    if (!(sameApp && samePort)) {
                        next.put(o);
                    }
                }
                writeJsonArray(peersJsonFile(ctx), next);
            }
            CraftLauncherActivity.deliverLinksChanged();
            out.putBoolean("ok", true);
            return out;
        }
        return out;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Context ctx = getContext();
        if (ctx == null || uri == null) {
            throw new FileNotFoundException("Invalid URI");
        }
        List<String> segs = uri.getPathSegments();
        if (segs.size() < 3 || !"files".equals(segs.get(0))) {
            throw new FileNotFoundException("Unsupported path: " + uri);
        }
        String bucket = segs.get(1);
        if ("fonts".equals(bucket)) {
            if (mode != null && mode.contains("w")) {
                throw new FileNotFoundException("Fonts bucket is read-only");
            }
            String safeName = safeSegment(segs.get(2));
            File font = findFontByName(ctx, safeName);
            if (font == null || !font.exists()) {
                throw new FileNotFoundException("Font not found: " + safeName);
            }
            return ParcelFileDescriptor.open(font, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        if ("links".equals(bucket) && segs.size() >= 4) {
            String linkId = safeSegment(segs.get(2));
            String fileName = safeSegment(segs.get(3));
            if (linkId.isEmpty() || fileName.isEmpty()) {
                throw new FileNotFoundException("Invalid link file path");
            }
            File dir = new File(linkRoot(ctx), "links/" + linkId);
            if (!dir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
            }
            File target = new File(dir, fileName);
            int pfdMode = ParcelFileDescriptor.parseMode(mode != null ? mode : "r");
            return ParcelFileDescriptor.open(target, pfdMode);
        }
        throw new FileNotFoundException("Unknown bucket: " + bucket);
    }

    @Override
    public String getType(Uri uri) {
        return "application/octet-stream";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
