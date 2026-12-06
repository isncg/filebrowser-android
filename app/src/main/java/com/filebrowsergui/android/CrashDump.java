package com.filebrowsergui.android;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileWriter;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Writes diagnostics where a shell (Termux) can read them.
 *
 * App-private files are unreadable from Termux on Android 11+, and MediaStore is the only
 * permission-free way to drop a file into the shared Download folder with targetSdk 34.
 */
public final class CrashDump {

    private CrashDump() {}

    public static void write(Context ctx, String name, String text) {
        // 1) always keep a copy in app storage
        try (FileWriter w = new FileWriter(new File(ctx.getFilesDir(), name), false)) {
            w.write(text);
        } catch (Throwable ignored) {
        }
        // 2) drop it in Download so the outside world can read it
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            insertDownload(ctx, name, text);
        }
    }

    /**
     * 同一个名字只保留一份：先找已存在的记录改写，找不到才新建。
     * 否则每 1.5 秒一次的网络诊断会在 Download 里堆出 fbgui-webview (1).txt、(2)…
     */
    private static void insertDownload(Context ctx, String name, String text) {
        Uri existing = findDownload(ctx, name);
        if (existing != null && overwrite(ctx, existing, text)) return;
        Uri uri = null;
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            uri = ctx.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return;
            if (!overwrite(ctx, uri, text)) throw new IllegalStateException("write failed");
        } catch (Throwable ignored) {
            if (uri != null) {
                try {
                    ctx.getContentResolver().delete(uri, null, null);
                } catch (Throwable ignored2) {
                }
            }
        }
    }

    /** 在 Download 里找同名的、由本应用写入的那一份。 */
    private static Uri findDownload(Context ctx, String name) {
        String where = MediaStore.MediaColumns.DISPLAY_NAME + "=?";
        String[] args = new String[]{name};
        try (android.database.Cursor c = ctx.getContentResolver().query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH},
                where, args, MediaStore.MediaColumns._ID + " DESC")) {
            while (c != null && c.moveToNext()) {
                String path = c.getString(1);
                if (path == null || path.equals(Environment.DIRECTORY_DOWNLOADS + "/")) {
                    return android.content.ContentUris.withAppendedId(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0));
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean overwrite(Context ctx, Uri uri, String text) {
        try (OutputStream os = ctx.getContentResolver().openOutputStream(uri, "wt")) {
            if (os == null) return false;
            os.write(text.getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String stamp() {
        return new SimpleDateFormat("MMdd-HHmmss", Locale.US).format(new Date());
    }
}
