package com.nanusharma.folio;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.util.Log;
import android.view.View;

import androidx.activity.result.ActivityResult;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@CapacitorPlugin(name = "FolioNative")
public class FolioNativePlugin extends Plugin {
    private static final String TAG = "FolioNative";
    private static final long STALE_CACHE_MS = 60L * 60L * 1000L; // 1 hour

    private static FolioNativePlugin instance;

    private final ExecutorService ioPool = Executors.newSingleThreadExecutor();
    private final Map<String, ExportSession> exports = new ConcurrentHashMap<>();
    private final Map<String, ImportSession> imports = new ConcurrentHashMap<>();
    private final List<JSObject> pendingImports = new ArrayList<>();
    private final Object pendingLock = new Object();

    private String pendingSaveExportId = null;
    private JSObject lastInsets = null;

    private static final class ExportSession {
        final String id;
        final File file;
        final String name;
        final String mime;
        BufferedOutputStream out;

        ExportSession(String id, File file, String name, String mime) throws IOException {
            this.id = id;
            this.file = file;
            this.name = name;
            this.mime = mime;
            this.out = new BufferedOutputStream(new FileOutputStream(file), 64 * 1024);
        }

        synchronized void append(byte[] bytes) throws IOException {
            if (out == null) throw new IOException("Export stream already closed");
            out.write(bytes);
        }

        synchronized void close() {
            if (out != null) {
                try {
                    out.flush();
                } catch (IOException ignored) {}
                try {
                    out.close();
                } catch (IOException ignored) {}
                out = null;
            }
        }
    }

    private static final class ImportSession {
        final String id;
        final File file;
        final String name;
        final String mime;
        final long size;
        final String relativePath;

        ImportSession(String id, File file, String name, String mime, long size, String relativePath) {
            this.id = id;
            this.file = file;
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.relativePath = relativePath;
        }

        JSObject toJS() {
            JSObject obj = new JSObject();
            obj.put("id", id);
            obj.put("name", name);
            obj.put("mime", mime);
            obj.put("size", size);
            if (relativePath != null) obj.put("relativePath", relativePath);
            return obj;
        }
    }

    @Override
    public void load() {
        super.load();
        instance = this;
        cleanupOldCacheFiles();
        installInsetsListener();
        // Capture cold-start intent if Activity launched via Open With / Share To
        if (getActivity() != null && getActivity().getIntent() != null) {
            handleIncomingIntent(getActivity().getIntent());
        }
    }

    @Override
    protected void handleOnDestroy() {
        if (instance == this) instance = null;
        for (ExportSession s : exports.values()) s.close();
        exports.clear();
        ioPool.shutdownNow();
        super.handleOnDestroy();
    }

    public static void dispatchIntent(Intent intent) {
        FolioNativePlugin p = instance;
        if (p != null && intent != null) {
            p.handleIncomingIntent(intent);
        }
    }

    public static void dispatchBackground() {
        FolioNativePlugin p = instance;
        if (p != null) {
            p.notifyListeners("appBackground", new JSObject(), false);
        }
    }

    private void cleanupOldCacheFiles() {
        ioPool.execute(() -> {
            long cutoff = System.currentTimeMillis() - STALE_CACHE_MS;
            for (String sub : new String[]{"exports", "imports"}) {
                File dir = new File(getContext().getCacheDir(), sub);
                File[] files = dir.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    if (f.isFile() && f.lastModified() < cutoff) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }
        });
    }

    private void installInsetsListener() {
        Activity act = getActivity();
        if (act == null || act.getWindow() == null) return;
        View root = act.findViewById(android.R.id.content);
        if (root == null) root = act.getWindow().getDecorView();
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            JSObject js = computeInsets(insets);
            lastInsets = js;
            notifyListeners("windowInsets", js, true);
            return ViewCompat.onApplyWindowInsets(v, insets);
        });
        root.post(() -> ViewCompat.requestApplyInsets(act.getWindow().getDecorView()));
    }

    private JSObject computeInsets(WindowInsetsCompat insets) {
        float density = getContext().getResources().getDisplayMetrics().density;
        if (density <= 0f) density = 1f;
        Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
        JSObject obj = new JSObject();
        obj.put("top", Math.round(bars.top / density));
        obj.put("bottom", Math.round(bars.bottom / density));
        obj.put("left", Math.round(bars.left / density));
        obj.put("right", Math.round(bars.right / density));
        return obj;
    }

    @PluginMethod
    public void getWindowInsets(PluginCall call) {
        if (lastInsets != null) {
            call.resolve(lastInsets);
            return;
        }
        Activity act = getActivity();
        if (act != null && act.getWindow() != null) {
            WindowInsetsCompat wi = ViewCompat.getRootWindowInsets(act.getWindow().getDecorView());
            if (wi != null) {
                lastInsets = computeInsets(wi);
                call.resolve(lastInsets);
                return;
            }
        }
        JSObject zero = new JSObject();
        zero.put("top", 0);
        zero.put("bottom", 0);
        zero.put("left", 0);
        zero.put("right", 0);
        call.resolve(zero);
    }

    // ------------------------------------------------------------------ Export (streaming)
    @PluginMethod
    public void beginExport(PluginCall call) {
        cleanupOldCacheFiles();
        String name = sanitizeFileName(call.getString("name", "folio-export.bin"));
        String mime = call.getString("mime", "application/octet-stream");
        String id = UUID.randomUUID().toString();
        File dir = new File(getContext().getCacheDir(), "exports");
        if (!dir.exists() && !dir.mkdirs()) {
            call.reject("Could not create export cache directory");
            return;
        }
        File target = new File(dir, id + "_" + name);
        try {
            exports.put(id, new ExportSession(id, target, name, mime));
            JSObject ret = new JSObject();
            ret.put("id", id);
            call.resolve(ret);
        } catch (IOException e) {
            call.reject("Could not open export file: " + e.getMessage());
        }
    }

    @PluginMethod
    public void appendExportChunk(PluginCall call) {
        String id = call.getString("id");
        String data = call.getString("data");
        if (id == null || data == null) {
            call.reject("Missing id or data");
            return;
        }
        ExportSession s = exports.get(id);
        if (s == null) {
            call.reject("Unknown export id");
            return;
        }
        try {
            byte[] bytes = Base64.decode(data, Base64.DEFAULT);
            s.append(bytes);
            call.resolve();
        } catch (Exception e) {
            s.close();
            exports.remove(id);
            //noinspection ResultOfMethodCallIgnored
            s.file.delete();
            call.reject("Failed writing export chunk: " + e.getMessage());
        }
    }

    @PluginMethod
    public void abortExport(PluginCall call) {
        String id = call.getString("id");
        if (id != null) {
            ExportSession s = exports.remove(id);
            if (s != null) {
                s.close();
                //noinspection ResultOfMethodCallIgnored
                s.file.delete();
            }
        }
        call.resolve();
    }

    @PluginMethod
    public void presentExport(PluginCall call) {
        String id = call.getString("id");
        String title = call.getString("title", "Folio");
        ExportSession s = id != null ? exports.get(id) : null;
        if (s == null) {
            call.reject("Unknown export id");
            return;
        }
        s.close();
        Activity act = getActivity();
        if (act == null || act.isFinishing()) {
            cleanupExport(id);
            call.reject("Activity unavailable");
            return;
        }
        act.runOnUiThread(() -> {
            final boolean[] acted = {false};
            AlertDialog dlg = new AlertDialog.Builder(act)
                    .setTitle(s.name)
                    .setItems(new CharSequence[]{"Save to device", "Share"}, (dialog, which) -> {
                        acted[0] = true;
                        if (which == 0) {
                            launchSaveExport(call, s);
                        } else {
                            launchShareExport(call, s, title);
                        }
                    })
                    .setNegativeButton("Cancel", (dialog, which) -> {
                        acted[0] = true;
                        cleanupExport(s.id);
                        JSObject r = new JSObject();
                        r.put("cancelled", true);
                        call.resolve(r);
                    })
                    .setOnDismissListener(dialog -> {
                        if (!acted[0]) {
                            cleanupExport(s.id);
                            JSObject r = new JSObject();
                            r.put("cancelled", true);
                            call.resolve(r);
                        }
                    })
                    .create();
            dlg.show();
        });
    }

    private void launchSaveExport(PluginCall call, ExportSession s) {
        pendingSaveExportId = s.id;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(s.mime != null && !s.mime.isEmpty() ? s.mime : "application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, s.name);
        startActivityForResult(call, intent, "handleSaveExportResult");
    }

    @ActivityCallback
    private void handleSaveExportResult(PluginCall call, ActivityResult result) {
        String id = pendingSaveExportId != null ? pendingSaveExportId : (call != null ? call.getString("id") : null);
        pendingSaveExportId = null;
        if (call == null) {
            cleanupExport(id);
            return;
        }
        ExportSession s = id != null ? exports.get(id) : null;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null || s == null) {
            cleanupExport(id);
            JSObject r = new JSObject();
            r.put("cancelled", true);
            call.resolve(r);
            return;
        }
        Uri dest = result.getData().getData();
        ioPool.execute(() -> {
            try (InputStream in = new FileInputStream(s.file);
                 OutputStream out = getContext().getContentResolver().openOutputStream(dest, "wt")) {
                if (out == null) throw new IOException("Could not open destination stream");
                copyStream(in, out);
                out.flush();
                JSObject r = new JSObject();
                r.put("saved", true);
                r.put("cancelled", false);
                call.resolve(r);
            } catch (Exception e) {
                call.reject("Save failed: " + e.getMessage());
            } finally {
                cleanupExport(id);
            }
        });
    }

    private void launchShareExport(PluginCall call, ExportSession s, String title) {
        try {
            String authority = getContext().getPackageName() + ".fileprovider";
            Uri uri = FileProvider.getUriForFile(getContext(), authority, s.file);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(s.mime != null && !s.mime.isEmpty() ? s.mime : "application/octet-stream");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, title);
            send.setClipData(ClipData.newRawUri(s.name, uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(send, title != null ? title : s.name);
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getActivity().startActivity(chooser);
            // Keep cached file briefly so receiving apps can read it; stale files are purged later
            exports.remove(s.id);
            JSObject r = new JSObject();
            r.put("shared", true);
            r.put("cancelled", false);
            call.resolve(r);
        } catch (Exception e) {
            cleanupExport(s.id);
            call.reject("Share failed: " + e.getMessage());
        }
    }

    private void cleanupExport(String id) {
        if (id == null) return;
        ExportSession s = exports.remove(id);
        if (s != null) {
            s.close();
            //noinspection ResultOfMethodCallIgnored
            s.file.delete();
        }
    }

    // ------------------------------------------------------------------ Import pickers (SAF)
    @PluginMethod
    public void pickFiles(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/pdf",
                "application/epub+zip",
                "text/plain",
                "text/markdown",
                "text/x-markdown",
                "application/zip",
                "application/x-zip-compressed",
                "application/octet-stream"
        });
        startActivityForResult(call, intent, "handlePickFilesResult");
    }

    @PluginMethod
    public void pickBackup(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/zip",
                "application/x-zip-compressed",
                "application/octet-stream"
        });
        startActivityForResult(call, intent, "handlePickBackupResult");
    }

    @PluginMethod
    public void pickFolder(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(call, intent, "handlePickFolderResult");
    }

    @ActivityCallback
    private void handlePickFilesResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
            JSObject r = new JSObject();
            r.put("files", new JSArray());
            r.put("cancelled", true);
            call.resolve(r);
            return;
        }
        List<Uri> uris = extractUris(result.getData());
        ioPool.execute(() -> {
            JSArray out = new JSArray();
            for (Uri uri : uris) {
                try {
                    String name = queryDisplayName(uri, "document");
                    String mime = resolveMime(uri, name);
                    if (!isSupportedImport(name, mime, true)) continue;
                    ImportSession s = stageUri(uri, name, mime, null);
                    if (s != null) out.put(s.toJS());
                } catch (Exception e) {
                    Log.w(TAG, "Failed staging picked file: " + uri, e);
                }
            }
            JSObject r = new JSObject();
            r.put("files", out);
            call.resolve(r);
        });
    }

    @ActivityCallback
    private void handlePickBackupResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            JSObject r = new JSObject();
            r.put("files", new JSArray());
            r.put("cancelled", true);
            call.resolve(r);
            return;
        }
        Uri uri = result.getData().getData();
        ioPool.execute(() -> {
            JSArray out = new JSArray();
            try {
                String name = queryDisplayName(uri, "backup.zip");
                String mime = resolveMime(uri, name);
                ImportSession s = stageUri(uri, name, mime, null);
                if (s != null) out.put(s.toJS());
            } catch (Exception e) {
                Log.w(TAG, "Failed staging backup: " + uri, e);
            }
            JSObject r = new JSObject();
            r.put("files", out);
            call.resolve(r);
        });
    }

    @ActivityCallback
    private void handlePickFolderResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) {
            JSObject r = new JSObject();
            r.put("files", new JSArray());
            r.put("cancelled", true);
            call.resolve(r);
            return;
        }
        Uri treeUri = result.getData().getData();
        ioPool.execute(() -> {
            JSArray out = new JSArray();
            try {
                String rootDocId = DocumentsContract.getTreeDocumentId(treeUri);
                String rootName = queryTreeDocName(treeUri, rootDocId);
                if (rootName == null || rootName.trim().isEmpty()) rootName = "Imported shelf";
                walkDocumentTree(treeUri, rootDocId, rootName, out, 0);
            } catch (Exception e) {
                Log.e(TAG, "Failed walking folder tree", e);
                call.reject("Could not read folder: " + e.getMessage());
                return;
            }
            JSObject r = new JSObject();
            r.put("files", out);
            r.put("cancelled", false);
            call.resolve(r);
        });
    }

    private void walkDocumentTree(Uri treeUri, String parentDocId, String relPrefix, JSArray out, int depth) {
        if (depth > 8) return;
        Uri childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        String[] projection = new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
        };
        ContentResolver cr = getContext().getContentResolver();
        try (Cursor c = cr.query(childrenUri, projection, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String docId = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                if (name == null || name.startsWith(".") || "__MACOSX".equals(name)) continue;
                String relPath = relPrefix + "/" + name;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    walkDocumentTree(treeUri, docId, relPath, out, depth + 1);
                } else if (isSupportedImport(name, mime, false)) {
                    Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
                    try {
                        ImportSession s = stageUri(docUri, name, guessMime(name, mime), relPath);
                        if (s != null) out.put(s.toJS());
                    } catch (Exception e) {
                        Log.w(TAG, "Skipping unreadable file in tree: " + relPath, e);
                    }
                }
            }
        }
    }

    private String queryTreeDocName(Uri treeUri, String docId) {
        Uri docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId);
        try (Cursor c = getContext().getContentResolver().query(docUri, new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) {}
        return null;
    }

    // ------------------------------------------------------------------ Incoming intents (Open with / Share to)
    private void handleIncomingIntent(Intent intent) {
        String action = intent.getAction();
        if (action == null) return;
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_VIEW.equals(action)) {
            if (intent.getData() != null) uris.add(intent.getData());
        } else if (Intent.ACTION_SEND.equals(action)) {
            Uri stream = getStreamExtra(intent);
            if (stream != null) uris.add(stream);
            else uris.addAll(extractClipUris(intent));
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = getStreamListExtra(intent);
            if (list != null) uris.addAll(list);
            if (uris.isEmpty()) uris.addAll(extractClipUris(intent));
        } else {
            return;
        }
        if (uris.isEmpty()) return;

        // Stage immediately while temporary URI read permission is valid
        String fallbackMime = intent.getType();
        ioPool.execute(() -> {
            JSArray jsArr = new JSArray();
            List<JSObject> staged = new ArrayList<>();
            for (Uri uri : uris) {
                try {
                    String name = queryDisplayName(uri, fallbackNameForMime(fallbackMime));
                    String mime = guessMime(name, fallbackMime != null ? fallbackMime : resolveMime(uri, name));
                    if (!isSupportedImport(name, mime, false)) continue;
                    ImportSession s = stageUri(uri, name, mime, null);
                    if (s != null) {
                        JSObject obj = s.toJS();
                        staged.add(obj);
                        jsArr.put(obj);
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed staging incoming intent URI: " + uri, e);
                }
            }
            if (staged.isEmpty()) return;
            // Clear action so configuration changes never replay the same file
            intent.setAction(Intent.ACTION_MAIN);
            if (hasListeners("incomingFiles")) {
                JSObject payload = new JSObject();
                payload.put("files", jsArr);
                notifyListeners("incomingFiles", payload, false);
            } else {
                synchronized (pendingLock) {
                    pendingImports.addAll(staged);
                }
            }
        });
    }

    @PluginMethod
    public void consumePendingImports(PluginCall call) {
        JSArray arr = new JSArray();
        synchronized (pendingLock) {
            for (JSObject obj : pendingImports) arr.put(obj);
            pendingImports.clear();
        }
        JSObject ret = new JSObject();
        ret.put("files", arr);
        call.resolve(ret);
    }

    // ------------------------------------------------------------------ Import chunk reader
    @PluginMethod
    public void readImportChunk(PluginCall call) {
        String id = call.getString("id");
        long offset = call.getLong("offset", 0L);
        int length = call.getInt("length", 1024 * 1024);
        ImportSession s = id != null ? imports.get(id) : null;
        if (s == null) {
            call.reject("Unknown import id");
            return;
        }
        if (length <= 0 || length > 4 * 1024 * 1024) length = 1024 * 1024;
        final int readLen = length;
        ioPool.execute(() -> {
            try (RandomAccessFile raf = new RandomAccessFile(s.file, "r")) {
                long fileLen = raf.length();
                if (offset >= fileLen) {
                    JSObject r = new JSObject();
                    r.put("data", "");
                    r.put("length", 0);
                    r.put("eof", true);
                    call.resolve(r);
                    return;
                }
                raf.seek(offset);
                int toRead = (int) Math.min(readLen, fileLen - offset);
                byte[] buf = new byte[toRead];
                int actual = 0;
                while (actual < toRead) {
                    int n = raf.read(buf, actual, toRead - actual);
                    if (n < 0) break;
                    actual += n;
                }
                byte[] exact = actual == buf.length ? buf : java.util.Arrays.copyOf(buf, actual);
                JSObject r = new JSObject();
                r.put("data", Base64.encodeToString(exact, Base64.NO_WRAP));
                r.put("length", actual);
                r.put("eof", offset + actual >= fileLen);
                call.resolve(r);
            } catch (Exception e) {
                call.reject("Failed reading import chunk: " + e.getMessage());
            }
        });
    }

    @PluginMethod
    public void releaseImport(PluginCall call) {
        String id = call.getString("id");
        if (id != null) {
            ImportSession s = imports.remove(id);
            if (s != null) {
                //noinspection ResultOfMethodCallIgnored
                s.file.delete();
            }
        }
        call.resolve();
    }

    // ------------------------------------------------------------------ Helpers
    private ImportSession stageUri(Uri uri, String name, String mime, String relPath) throws IOException {
        File dir = new File(getContext().getCacheDir(), "imports");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Could not create import cache directory");
        }
        String id = UUID.randomUUID().toString();
        File dst = new File(dir, id);
        long total;
        try (InputStream in = getContext().getContentResolver().openInputStream(uri);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst), 64 * 1024)) {
            if (in == null) return null;
            total = copyStream(in, out);
            out.flush();
        }
        ImportSession s = new ImportSession(id, dst, name, mime, total, relPath);
        imports.put(id, s);
        return s;
    }

    private static long copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
            total += n;
        }
        return total;
    }

    private List<Uri> extractUris(Intent data) {
        List<Uri> out = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) out.add(u);
            }
        } else if (data.getData() != null) {
            out.add(data.getData());
        }
        return out;
    }

    private List<Uri> extractClipUris(Intent intent) {
        List<Uri> out = new ArrayList<>();
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) out.add(u);
            }
        }
        return out;
    }

    @SuppressWarnings("deprecation")
    private Uri getStreamExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
        }
        return intent.getParcelableExtra(Intent.EXTRA_STREAM);
    }

    @SuppressWarnings("deprecation")
    private ArrayList<Uri> getStreamListExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
        }
        return intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
    }

    private String queryDisplayName(Uri uri, String fallback) {
        if ("content".equals(uri.getScheme())) {
            try (Cursor c = getContext().getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    String n = c.getString(0);
                    if (n != null && !n.trim().isEmpty()) return n.trim();
                }
            } catch (Exception ignored) {}
        }
        String last = uri.getLastPathSegment();
        if (last != null && !last.trim().isEmpty()) {
            int slash = last.lastIndexOf('/');
            return (slash >= 0 ? last.substring(slash + 1) : last).trim();
        }
        return fallback;
    }

    private String resolveMime(Uri uri, String name) {
        String m = null;
        try {
            m = getContext().getContentResolver().getType(uri);
        } catch (Exception ignored) {}
        return guessMime(name, m);
    }

    private static String guessMime(String name, String hint) {
        String low = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (low.endsWith(".pdf")) return "application/pdf";
        if (low.endsWith(".epub")) return "application/epub+zip";
        if (low.endsWith(".zip")) return "application/zip";
        if (low.endsWith(".md") || low.endsWith(".markdown")) return "text/markdown";
        if (low.endsWith(".txt") || low.endsWith(".text")) return "text/plain";
        if (hint != null && !hint.isEmpty() && !"application/octet-stream".equals(hint)) return hint;
        return "application/octet-stream";
    }

    private static String fallbackNameForMime(String mime) {
        if (mime == null) return "document.pdf";
        if (mime.contains("epub")) return "book.epub";
        if (mime.contains("markdown")) return "note.md";
        if (mime.startsWith("text/")) return "note.txt";
        return "document.pdf";
    }

    private static boolean isSupportedImport(String name, String mime, boolean allowZip) {
        String low = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (low.endsWith(".pdf") || low.endsWith(".epub") || low.endsWith(".txt") || low.endsWith(".text") || low.endsWith(".md") || low.endsWith(".markdown")) {
            return true;
        }
        if (allowZip && low.endsWith(".zip")) return true;
        if (mime == null) return false;
        if (mime.equals("application/pdf") || mime.equals("application/epub+zip") || mime.equals("text/plain") || mime.equals("text/markdown") || mime.equals("text/x-markdown")) {
            return true;
        }
        return allowZip && (mime.equals("application/zip") || mime.equals("application/x-zip-compressed"));
    }

    private static String sanitizeFileName(String name) {
        String clean = name.replaceAll("[\\\\/:*?\"<>|\\u0000-\\u001f]+", "_").trim();
        return clean.isEmpty() ? "export.bin" : clean;
    }
}
