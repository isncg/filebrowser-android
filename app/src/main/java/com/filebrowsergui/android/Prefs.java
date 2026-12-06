package com.filebrowsergui.android;

import android.content.Context;
import android.content.SharedPreferences;

/** Persisted configuration used to build the filebrowser command line. */
public final class Prefs {

    private static final String FILE = "fbgui";
    public static final int DEFAULT_PORT = 8080;
    public static final String DEFAULT_ROOT = "/storage/emulated/0";

    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        this.sp = ctx.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public int port() {
        int p = sp.getInt("port", DEFAULT_PORT);
        return (p >= 1024 && p <= 65535) ? p : DEFAULT_PORT;
    }

    public void setPort(int port) {
        sp.edit().putInt("port", port).apply();
    }

    public boolean bindLan() {
        return sp.getBoolean("bindLan", false);
    }

    public void setBindLan(boolean lan) {
        sp.edit().putBoolean("bindLan", lan).apply();
    }

    public String bindAddress() {
        return bindLan() ? "0.0.0.0" : "127.0.0.1";
    }

    public String rootDir() {
        String r = sp.getString("root", DEFAULT_ROOT);
        return (r == null || r.isEmpty()) ? DEFAULT_ROOT : r;
    }

    public void setRootDir(String root) {
        sp.edit().putString("root", root).apply();
    }

    public String adminUser() {
        String u = sp.getString("adminUser", "admin");
        return (u == null || u.trim().isEmpty()) ? "admin" : u.trim();
    }

    public void setAdminUser(String user) {
        sp.edit().putString("adminUser", user).apply();
    }

    /** Last applied admin password (shown on the home screen and pre-copied for the browser login). */
    public String adminPassword() {
        return sp.getString("adminPassword", "");
    }

    public void setAdminPassword(String pw) {
        sp.edit().putString("adminPassword", pw == null ? "" : pw).apply();
    }

    /** True when the password changed and still has to be pushed into the database. */
    public boolean passwordDirty() {
        return sp.getBoolean("passwordDirty", false);
    }

    private static final String KEY_ASKED = "keepalive_asked";

    /** 是否已经提示过后台保活设置（只提示一次，别反复打扰）。 */
    public boolean keepAliveAsked() {
        return sp.getBoolean(KEY_ASKED, false);
    }

    public void setKeepAliveAsked(boolean v) {
        sp.edit().putBoolean(KEY_ASKED, v).apply();
    }

    /** 上一次「后台被冻结」提示对应的时间戳；同一个冻结事件只提示一次。 */
    public long freezeNoticeAt() {
        return sp.getLong("freeze_notice_at", 0L);
    }

    public void setFreezeNoticeAt(long at) {
        sp.edit().putLong("freeze_notice_at", at).apply();
    }

    public void setPasswordDirty(boolean dirty) {
        sp.edit().putBoolean("passwordDirty", dirty).apply();
    }

    public boolean thumbnails() {
        return sp.getBoolean("thumbs", true);
    }

    public void setThumbnails(boolean on) {
        sp.edit().putBoolean("thumbs", on).apply();
    }

    public boolean autostart() {
        return sp.getBoolean("autostart", false);
    }

    public void setAutostart(boolean on) {
        sp.edit().putBoolean("autostart", on).apply();
    }

    /** 当前（或上次）filebrowser 进程的 pid，用来清理 App 被强杀后遗留的孤儿进程。 */
    public int serverPid() {
        return sp.getInt("serverPid", 0);
    }

    public void setServerPid(int pid) {
        sp.edit().putInt("serverPid", pid).apply();
    }
}
