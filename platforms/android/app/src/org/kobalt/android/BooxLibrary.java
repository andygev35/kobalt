package org.kobalt.android;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.util.Log;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Mirrors reading state into the BOOX library, so firmware features such as the
 * stock sleep screen's current-book cover and progress follow Kobalt. Updates
 * only rows the firmware already indexed; failure never affects reading.
 */
public final class BooxLibrary {
    private static final String TAG = "KobaltBOOX";
    private static final Uri METADATA =
            Uri.parse("content://com.onyx.content.database.ContentProvider/Metadata");
    private static final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "kobalt-boox-library");
        thread.setDaemon(true);
        return thread;
    });

    private BooxLibrary() { }

    private static boolean isOnyx() {
        return "ONYX".equalsIgnoreCase(Build.MANUFACTURER) || "ONYX".equalsIgnoreCase(Build.BRAND);
    }

    /** Called from native code on the GUI thread; returns at once. */
    public static void record(Context context, String key, int page, int pages, double fraction) {
        if (!isOnyx() || pages <= 0 || page < 0) return;
        final Context application = context.getApplicationContext();
        final long now = System.currentTimeMillis();
        worker.execute(() -> {
            try {
                write(application, key, page, pages, fraction, now);
            } catch (RuntimeException error) {
                Log.w(TAG, "Library update failed", error);
            }
        });
    }

    private static void write(Context context, String key, int page, int pages,
                              double fraction, long now) {
        ContentResolver resolver = context.getContentResolver();
        String path = nativePath(key);
        if (path == null) path = pathFromName(context, resolver, key);
        if (path == null) return;
        String where = "nativeAbsolutePath=?";
        String[] args = { path };
        boolean known;
        try (Cursor cursor = resolver.query(METADATA, new String[] { "nativeAbsolutePath" },
                where, args, null)) {
            known = cursor != null && cursor.moveToFirst();
        }
        if (!known) {
            Log.i(TAG, "Not in BOOX library yet: " + path);
            return;
        }
        ContentValues values = new ContentValues();
        values.put("lastAccess", now);
        values.put("progress", Math.min(page + 1, pages) + "/" + pages);
        values.put("readingStatus", fraction >= 0.99 ? 2 : 1);
        int rows = resolver.update(METADATA, values, where, args);
        Log.i(TAG, "Updated " + rows + " row(s) for " + path);
    }

    /**
     * A book opened from another app is copied into Kobalt's private storage, where the
     * library has no row. Find the original by the file name Kobalt remembered, and only
     * when exactly one indexed file has that name.
     */
    private static String pathFromName(Context context, ContentResolver resolver, String key) {
        String name = context.getSharedPreferences("book-filenames", Context.MODE_PRIVATE)
                .getString(key, null);
        if (name == null || name.isEmpty() || name.indexOf('/') >= 0) return null;
        String escaped = name.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        String found = null;
        try (Cursor cursor = resolver.query(METADATA, new String[] { "nativeAbsolutePath" },
                "nativeAbsolutePath LIKE ? ESCAPE '\\'", new String[] { "%/" + escaped }, null)) {
            while (cursor != null && cursor.moveToNext()) {
                if (found != null) {
                    Log.i(TAG, "Several library files named " + name + "; not updating");
                    return null;
                }
                found = cursor.getString(0);
            }
        }
        if (found == null) Log.i(TAG, "No library file named " + name);
        return found;
    }

    /** The shared-storage path of an Android document key, or null if it has none. */
    static String nativePath(String key) {
        if (key == null) return null;
        if (key.startsWith("/")) {
            // Only shared storage is indexed; Kobalt's private copies are not.
            return key.startsWith("/storage/") || key.startsWith("/sdcard/")
                    ? new File(key).getPath() : null;
        }
        Uri uri = Uri.parse(key);
        if (!"content".equals(uri.getScheme())
                || !"com.android.externalstorage.documents".equals(uri.getAuthority())) return null;
        java.util.List<String> segments = uri.getPathSegments();
        int index = segments.indexOf("document");
        if (index < 0 || index + 1 >= segments.size()) return null;
        String id = segments.get(index + 1);
        int colon = id.indexOf(':');
        if (colon <= 0 || colon == id.length() - 1) return null;
        String volume = id.substring(0, colon), relative = id.substring(colon + 1);
        if (relative.contains("..")) return null;
        String root = "primary".equals(volume) ? "/storage/emulated/0" : "/storage/" + volume;
        return root + "/" + relative;
    }
}
