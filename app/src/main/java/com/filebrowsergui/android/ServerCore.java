package com.filebrowsergui.android;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Owns the bundled filebrowser process: database bootstrap, argv assembly, log capture,
 * crash restart policy. All state is static so the UI and the foreground service share it.
 */
public final class ServerCore {

    public enum State { STOPPED, STARTING, RUNNING, ERROR }

    public static final String ACTION_STATE = "com.filebrowsergui.android.SERVER_STATE";

    private static final String TAG = "FBGui";
    private static final Object LOCK = new Object();
    private static final ArrayDeque<String> LOG = new ArrayDeque<>();
    private static final int LOG_MAX = 800;

    private static volatile State state = State.STOPPED;
    private static volatile long startedAt = 0L;
    private static volatile String lastError = "";
    private static volatile boolean stopping = false;
    private static volatile Process process;
    private static volatile int restarts = 0;
    private static volatile int loginRepairs = 0;
    /** 每次启动递增；旧的服务线程看到世代号变了必须立刻退出，避免拉起第二个进程抢数据库锁。 */
    private static final java.util.concurrent.atomic.AtomicInteger generation =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 终态错误：不会自动重试了，前台服务应释放唤醒锁并退出。 */
    private static volatile boolean terminalError = false;
    /** 最近一次 execOnce 的完整输出，用来判断 filebrowser 的具体报错。 */
    private static volatile String lastExecOutput = "";
    private static volatile long restartWindow = 0L;

    private ServerCore() {}

    public static State state() {
        return state;
    }

    public static long startedAt() {
        return startedAt;
    }

    public static String lastError() {
        return lastError;
    }

    /** 已经落到终态、不会再自动重试：前台服务据此释放唤醒锁并退出。 */
    public static boolean isTerminalError() {
        return terminalError;
    }

    /**
     * 最近一次被系统冻结的时间与时长。前台服务在主线程心跳断档时登记，
     * 主页据此提示用户去系统里放行「后台运行」——这是唯一能让浏览器不再卡住的开关。
     */
    private static volatile long lastFreezeAt = 0L;
    private static volatile long lastFreezeSeconds = 0L;

    public static long lastFreezeAt() {
        return lastFreezeAt;
    }

    public static long lastFreezeSeconds() {
        return lastFreezeSeconds;
    }

    public static void noteFreeze(long seconds) {
        lastFreezeSeconds = seconds;
        lastFreezeAt = System.currentTimeMillis();
    }

    public static boolean isActive() {
        State s = state;
        return s == State.RUNNING || s == State.STARTING;
    }

    public static String binaryPath(Context ctx) {
        return new File(ctx.getApplicationInfo().nativeLibraryDir, "libfbserver.so").getAbsolutePath();
    }

    /**
     * 界面和「浏览器打开」实际使用的地址：绑定 0.0.0.0 时用网卡真实获得的 IP
     * （WiFi/热点优先，其次 5G 蜂窝），仅本机监听时用回环地址。
     */
    public static String host(Context ctx) {
        if (new Prefs(ctx).bindLan()) {
            String ip = StorageUtil.boundIp();
            if (ip != null) return ip;
        }
        return "127.0.0.1";
    }

    public static String url(Context ctx) {
        return "http://" + host(ctx) + ":" + new Prefs(ctx).port() + "/";
    }

    /** 本机访问固定走回环：0.0.0.0 监听时回环依然可用，WiFi 掉线也不受影响。 */
    public static String loopbackUrl(Context ctx) {
        return "http://127.0.0.1:" + new Prefs(ctx).port() + "/";
    }

    public static String logText() {
        synchronized (LOCK) {
            if (LOG.isEmpty()) return "";
            return String.join("\n", LOG);
        }
    }

    public static void clearLog() {
        synchronized (LOCK) {
            LOG.clear();
        }
    }

    /** 让前台服务也能往运行日志里写一行。 */
    public static void logLine(String line) {
        log(line);
    }

    /**
     * 进程还活着但 HTTP 完全不通（被系统冻结、卡在 I/O、内部死锁）时的自愈入口。
     * 由前台服务的健康检查调用：停掉再看能不能拉起，拉不起来就落到 ERROR 并说明原因。
     */
    public static void restartHung(final Context ctx) {
        synchronized (ServerCore.class) {
            if (state != State.RUNNING) return;
        }
        log("› 健康检查连续失败：内核无响应，强制重启");
        stop(ctx);
        start(ctx);
    }

    private static void log(String line) {
        synchronized (LOCK) {
            LOG.addLast(line);
            while (LOG.size() > LOG_MAX) LOG.removeFirst();
        }
    }

    private static void setState(Context ctx, State s, String error) {
        state = s;
        if (error != null) lastError = error;
        Intent i = new Intent(ACTION_STATE);
        i.setPackage(ctx.getPackageName());
        ctx.sendBroadcast(i);
    }

    /**
     * 落到终态：标记 terminalError（前台服务据此释放唤醒锁并退出），
     * 并把运行日志留一份到 Download。瞬时崩溃（会自动重试）不走这里，
     * 否则一次崩溃风暴会在 Download 里堆出三四份几乎相同的日志。
     */
    private static void failTerminal(Context ctx, String why) {
        log("✗ " + why);
        setState(ctx, State.ERROR, why);
        terminalError = true;
        CrashDump.write(ctx, "fbgui-error-" + CrashDump.stamp() + ".txt", safeLogText());
    }

    /** 落盘前过滤 bcrypt 哈希行，避免密码哈希躺进 Download。 */
    private static String safeLogText() {
        StringBuilder sb = new StringBuilder();
        synchronized (LOCK) {
            for (String line : LOG) {
                if (line.contains("$2a$") || line.contains("$2b$") || line.contains("$2y$")) continue;
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * Android app processes have no HOME/TMPDIR, and filebrowser's viper setup calls
     * homedir.Dir() which then shells out to `getent` and aborts with
     * `exec: "getent": executable file not found`. Always pin a home + temp dir.
     */
    private static ProcessBuilder newBuilder(Context ctx, List<String> cmd) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        File home = ctx.getFilesDir();
        pb.directory(home);
        java.util.Map<String, String> env = pb.environment();
        env.put("HOME", home.getAbsolutePath());
        env.put("TMPDIR", ctx.getCacheDir().getAbsolutePath());
        if (env.get("PATH") == null) env.put("PATH", "/system/bin");
        pb.redirectErrorStream(true);
        return pb;
    }

    /** Starts the server on a worker thread. Safe to call repeatedly. */
    public static void start(final Context ctx) {
        final int myGen;
        synchronized (ServerCore.class) {
            // STARTING 一律不重复启动；RUNNING 还要确认进程真的还在——
            // 否则「状态说在跑、进程已经没了」会让所有启动请求被吞掉。
            Process cur = process;
            boolean alive = cur != null && cur.isAlive();
            if (state == State.STARTING) return;
            if (state == State.RUNNING && alive) return;
            stopping = false;
            terminalError = false;
            lastError = "";
            startedAt = 0L;
            state = State.STARTING;
            myGen = generation.incrementAndGet();
            // 广播也在锁内：否则并发的 stop() 可能后发一条过期的 STOPPED 覆盖这次 STARTING
            setState(ctx, State.STARTING, "");
        }
        final Context app = ctx.getApplicationContext();
        // 收尾 + 启动都必须在工作线程：destroyOldProcess 最坏要等 7 秒
        // （旧进程卡在存储 I/O、SIGTERM 也不走），放主线程会直接 ANR。
        Thread t = new Thread(() -> {
            if (destroyOldProcess()) {
                if (stale(myGen)) return;
                failTerminal(app, "旧的内核进程无法结束（端口仍被占用），请重启 App 或手机");
                return;
            }
            runServer(app, myGen);
        }, "fb-server");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 结束上一个进程并等它真的退出（最多 5 秒），避免新实例撞上旧的数据库锁。
     *
     * @return true 表示旧进程还活着（SIGKILL 也没用，通常是卡在存储 I/O 的 D 状态）
     */
    private static boolean destroyOldProcess() {
        Process old = process;
        if (old == null || !old.isAlive()) {
            process = null;
            return false;
        }
        old.destroy();
        try {
            if (!old.waitFor(5, TimeUnit.SECONDS)) {
                old.destroyForcibly();
                old.waitFor(2, TimeUnit.SECONDS);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        boolean stuck = old.isAlive();
        if (stuck) log("✗ 旧的服务器进程杀不掉（可能卡在存储 I/O），端口仍被占用");
        process = null;
        return stuck;
    }

    public static void stop(final Context ctx) {
        // 与 start()/abortStart() 共用一个锁：三个线程（主线程按钮、健康检查、
        // 登录自检）都会改这几个字段，不加锁会出现「停止请求被 start 覆盖」
        synchronized (ServerCore.class) {
            generation.incrementAndGet();   // 让当前这个服务线程失效，避免它把自己当成崩溃再拉起一个实例
            stopping = true;
            terminalError = false;
            state = State.STOPPED;
            // 状态立刻落地：进程要几百毫秒才会真的退出，UI 不该继续显示「运行中」
            setState(ctx, State.STOPPED, "");
        }
        final Process p = process;
        if (p != null) {
            log("› 正在停止服务器…");
            p.destroy();
            Thread killer = new Thread(() -> {
                try {
                    if (!p.waitFor(6, TimeUnit.SECONDS)) {
                        log("› 进程未响应，强制结束");
                        p.destroyForcibly();
                    }
                } catch (InterruptedException ignored) {
                }
            }, "fb-kill");
            killer.setDaemon(true);
            killer.start();
        }
    }

    /**
     * 启动流程卡住时的收尾：把状态落到 ERROR（会连带把运行日志写进 Download），
     * 并强制清掉可能已经占着端口的子进程，否则下一次点「启动」还是起不来。
     */
    public static void abortStart(final Context ctx, String why) {
        synchronized (ServerCore.class) {
            generation.incrementAndGet();   // 让还在跑的启动线程自己退出
            stopping = true;
        }
        killStrayServers();        // SIGKILL，冻结中的进程也能杀掉
        Process p = process;
        if (p != null && p.isAlive()) {
            try {
                p.destroyForcibly();
            } catch (Throwable ignored) {
            }
        }
        process = null;
        failTerminal(ctx, why);
    }

    /** 内核子进程是否还活着（给前台服务做诊断用）。 */
    public static boolean childAlive() {
        Process p = process;
        return p != null && p.isAlive();
    }

    private static boolean stale(int gen) {
        return gen != generation.get();
    }

    /**
     * App 被系统强杀时子进程不会被回收，遗留的 filebrowser 会一直占着数据库锁和端口。
     * 扫描 /proc，同 UID 的进程命令行可读，找到内核进程直接结束。
     */
    private static void killStrayServers() {
        File[] entries = new File("/proc").listFiles();
        if (entries == null) return;
        int killed = 0;
        for (File p : entries) {
            String name = p.getName();
            if (!name.matches("\\d+")) continue;
            int pid;
            try {
                pid = Integer.parseInt(name);
            } catch (NumberFormatException e) {
                continue;
            }
            if (pid == android.os.Process.myPid()) continue;
            try {
                String cmd = new String(java.nio.file.Files.readAllBytes(
                        new File(p, "cmdline").toPath())).replace('\0', ' ').trim();
                if (cmd.contains("libfbserver.so")) {
                    log("› 发现遗留的内核进程 pid=" + pid + "，正在结束它");
                    android.os.Process.sendSignal(pid, 9);
                    killed++;
                }
            } catch (Throwable ignored) {
                // 其他 App 的 /proc 条目读不到，正常跳过
            }
        }
        if (killed > 0) {
            try {
                Thread.sleep(900);
            } catch (InterruptedException ignored) {
            }
            log("› 已清理 " + killed + " 个遗留进程");
        }
    }

    private static void runServer(Context ctx, int gen) {
        while (true) {
            Prefs prefs = new Prefs(ctx);
            try {
                if (stale(gen)) {
                    log("› 旧的启动实例已失效，退出");
                    return;
                }
                killStrayServers();
                String bin = binaryPath(ctx);
                if (!new File(bin).exists()) {
                    failTerminal(ctx, "内核缺失：" + bin);
                    return;
                }
                File db = new File(ctx.getFilesDir(), "filebrowser.db");
                if (db.exists() && db.length() < 4096) {
                    log("› 数据库文件损坏（" + db.length() + " 字节），删除后重建");
                    //noinspection ResultOfMethodCallIgnored
                    db.delete();
                }
                File root = new File(prefs.rootDir());
                if (!root.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    root.mkdirs();
                }
                if (!root.canRead() || !root.canWrite()) {
                    File fallback = ctx.getExternalFilesDir(null);
                    log("› 根目录不可读（" + root + "），回退到 " + fallback);
                    if (fallback != null) root = fallback;
                }
                if (stale(gen)) {
                    log("› 旧的启动实例已失效，退出");
                    return;
                }
                if (!db.exists()) {
                    log("› 首次启动：创建数据库");
                    int rc = execOnce(ctx, bin, new String[]{
                            "config", "init",
                            "-d", db.getPath(),
                            "-r", root.getPath(),
                            "-p", String.valueOf(prefs.port()),
                            "-a", prefs.bindAddress()
                    }, "init");
                    if (rc != 0) {
                        failTerminal(ctx, "初始化数据库失败（exit " + rc + "）");
                        return;
                    }
                    String pw = prefs.adminPassword();
                    if (pw.isEmpty()) {
                        pw = Passwords.generate();
                        prefs.setAdminPassword(pw);
                        log("› 已生成随机管理员密码，可在「设置」中查看与修改");
                    }
                    boolean created = setPasswordRaw(ctx, bin, db, prefs.adminUser(), pw);
                    if (created) {
                        log("› 管理员账号已创建（密码按你设置的写入，不做强度校验）");
                    } else {
                        log("› 直接写入失败，回退到 users add");
                        int rc2 = execOnce(ctx, bin, new String[]{
                                "users", "add", prefs.adminUser(), pw,
                                "--perm.admin", "--scope", "/", "--locale", "zh-cn",
                                "-d", db.getPath()
                        }, "init");
                        created = rc2 == 0;
                    }
                    prefs.setPasswordDirty(false);
                    if (!created) {
                        failTerminal(ctx, "创建管理员失败，请查看日志");
                        return;
                    }
                } else {
                    if (prefs.passwordDirty() && !prefs.adminPassword().isEmpty()) {
                        if (!syncPassword(ctx, bin, db, prefs, gen)) {
                            return;
                        }
                    }
                }
                if (stopping) {
                    // 若是 abortStart 触发的收尾，别把刚写好的 ERROR 覆盖成「已停止」
                    if (state != State.ERROR) setState(ctx, State.STOPPED, "");
                    return;
                }

                if (stale(gen)) {
                    log("› 旧的启动实例已失效，放弃启动");
                    return;
                }
                if (!portAvailable(prefs.port())) {
                    failTerminal(ctx, "端口 " + prefs.port() + " 已被占用，请在「设置」里换一个");
                    return;
                }
                List<String> cmd = new ArrayList<>();
                cmd.add(bin);
                cmd.add("-d"); cmd.add(db.getPath());
                cmd.add("-r"); cmd.add(root.getPath());
                cmd.add("-p"); cmd.add(String.valueOf(prefs.port()));
                cmd.add("-a"); cmd.add(prefs.bindAddress());
                cmd.add("--disableExec=true");
                // Android 的外部存储是 FUSE：按文件头探测类型要对每个文件先 open 再 read，
                // 8489 个文件的 DCIM/Camera 实测要 42 秒（关掉后 6.7 秒）。
                // 用扩展名判断类型对照片/视频/文档已经够用。
                cmd.add("--disableTypeDetectionByHeader");
                if (!prefs.thumbnails()) cmd.add("--disableThumbnails");
                if (prefs.bindLan()) cmd.add("--tokenExpirationTime=12h");

                log("› 启动： " + String.join(" ", cmd));
                ProcessBuilder pb = newBuilder(ctx, cmd);
                Process proc = pb.start();
                process = proc;
                if (stopping || stale(gen)) {
                    // 恰好在这几微秒里被要求停止：不要留下一个没人管的进程
                    proc.destroy();
                }
                pump(proc, ctx);
                int code = proc.waitFor();
                process = null;
                log("› 进程退出，code=" + code);

                if (stopping) {
                    // 若是 abortStart 触发的收尾，别把刚写好的 ERROR 覆盖成「已停止」
                    if (state != State.ERROR) setState(ctx, State.STOPPED, "");
                    return;
                }
                if (stale(gen)) {
                    log("› 属于旧实例的进程已退出，不做重启");
                    return;
                }
                // crash policy: at most 3 restarts per 5 minutes
                long now = System.currentTimeMillis();
                if (now - restartWindow > 5 * 60 * 1000L) {
                    restartWindow = now;
                    restarts = 0;
                }
                restarts++;
                if (restarts <= 3) {
                    setState(ctx, State.ERROR, "异常退出（code " + code + "），3 秒后重启…");
                    Thread.sleep(3000);
                    if (stale(gen) || stopping) return;
                    setState(ctx, State.STARTING, "");
                    continue;              // 同一线程进入下一轮，不再递归加深调用栈
                }
                failTerminal(ctx, "多次异常退出，已停止。请查看日志。");
                return;
            } catch (Exception e) {
                Log.e(TAG, "server failed", e);
                String msg = e.getMessage();
                failTerminal(ctx, msg == null || msg.trim().isEmpty() ? e.toString() : msg);
                return;
            }
        }
    }

    /**
     * 端口可用性预检：只有 BindException 才判定「被占用」，其他异常一律放行，避免误判。
     * 旧进程刚被 destroy 时端口可能还没释放，所以重试约 1.5 秒再看结论。
     */
    private static boolean portAvailable(int port) {
        for (int i = 0; i < 5; i++) {
            java.net.ServerSocket s = null;
            try {
                s = new java.net.ServerSocket();
                // 与 Go 的 net.Listen 一致：SO_REUSEADDR 让 TIME_WAIT 不会误报，
                // 只有真的还有进程在监听时 bind 才会失败。
                s.setReuseAddress(true);
                s.bind(new java.net.InetSocketAddress("127.0.0.1", port));
                return true;
            } catch (java.net.BindException e) {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return true;
                }
            } catch (Throwable ignored) {
                return true;          // 没法判断就交给 filebrowser 自己报错
            } finally {
                if (s != null) {
                    try {
                        s.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return false;
    }

    private static void pump(Process proc, Context ctx) {
        Thread t = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    log(line);
                    if (line.contains("Listening on") && !stopping) {
                        startedAt = System.currentTimeMillis();
                        setState(ctx, State.RUNNING, "");
                        if (!new Prefs(ctx).adminPassword().isEmpty()) {
                            // 必须在别的线程里做：这个线程是 stdout 的唯一读者，
                            // 它一阻塞，内核写满管道就会整体卡住
                            final Prefs snapshot = new Prefs(ctx);
                            Thread check = new Thread(() -> verifyLogin(ctx, snapshot), "fb-login-check");
                            check.setDaemon(true);
                            check.start();
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }, "fb-log");
        t.setDaemon(true);
        t.start();
    }

    /** 把 prefs 里的密码写进数据库；用户不存在则创建。返回 0=成功 1=密码太简单 2=失败。 */
    public static int applyPassword(Context ctx, String bin, File db, Prefs prefs) throws Exception {
        String pw = prefs.adminPassword();
        if (pw.isEmpty()) return 2;

        // 优先走「自算 bcrypt + users import」，这条路不受 filebrowser 的常见密码黑名单限制
        if (setPasswordRaw(ctx, bin, db, prefs.adminUser(), pw)) return 0;

        int rc = execOnce(ctx, bin, new String[]{
                "users", "update", prefs.adminUser(), "--password", pw, "-d", db.getPath()
        }, "pwd");
        if (rc == 0) return 0;
        if (lastExecOutput.contains("too easy")) return 1;
        rc = execOnce(ctx, bin, new String[]{
                "users", "add", prefs.adminUser(), pw,
                "--perm.admin", "--scope", "/", "--locale", "zh-cn", "-d", db.getPath()
        }, "pwd");
        if (rc == 0) return 0;
        if (lastExecOutput.contains("too easy")) return 1;
        return 2;
    }

    /**
     * 不受密码强度限制地写入密码：
     * 1) hash 子命令只做 bcrypt（不查黑名单）
     * 2) users export 导出整张用户表
     * 3) 改掉目标用户的 password 字段（没有就补一条）
     * 4) users import --overwrite 写回
     */
    public static boolean setPasswordRaw(Context ctx, String bin, File db, String user, String pw) {
        File tmp = new File(ctx.getCacheDir(), "users-import.json");
        try {
            if (!db.exists()) return false;

            String hash = null;
            int rc = execOnce(ctx, bin, new String[]{"hash", pw}, "hash");
            if (rc == 0) {
                for (String line : lastExecOutput.split("\n")) {
                    String t = line.trim();
                    if (t.startsWith("$2")) {
                        hash = t;
                        break;
                    }
                }
            }
            if (hash == null) {
                log("› 生成密码哈希失败");
                return false;
            }

            org.json.JSONArray arr = new org.json.JSONArray();
            execOnce(ctx, bin, new String[]{"users", "export", tmp.getPath(), "-d", db.getPath()}, "export");
            if (tmp.exists() && tmp.length() > 2) {
                String json = new String(java.nio.file.Files.readAllBytes(tmp.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8);
                arr = new org.json.JSONArray(json);
            }

            boolean found = false;
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject u = arr.getJSONObject(i);
                if (user.equals(u.optString("username"))) {
                    u.put("password", hash);
                    found = true;
                }
            }
            if (!found) {
                org.json.JSONObject u = new org.json.JSONObject();
                u.put("username", user);
                u.put("password", hash);
                u.put("scope", "/");
                u.put("locale", "zh-cn");
                u.put("viewMode", "list");
                u.put("lockPassword", false);
                org.json.JSONObject perm = new org.json.JSONObject();
                for (String k : new String[]{"admin", "execute", "create", "rename",
                        "modify", "delete", "share", "download"}) {
                    perm.put(k, true);
                }
                u.put("perm", perm);
                u.put("commands", new org.json.JSONArray());
                u.put("rules", new org.json.JSONArray());
                u.put("sorting", new org.json.JSONObject().put("by", "name").put("asc", false));
                arr.put(u);
            }

            java.nio.file.Files.write(tmp.toPath(),
                    arr.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            rc = execOnce(ctx, bin, new String[]{
                    "users", "import", tmp.getPath(), "--overwrite", "-d", db.getPath()
            }, "import");
            if (rc != 0) {
                log("› 导入用户表失败：" + lastExecOutput.trim());
                return false;
            }
            return true;
        } catch (Exception e) {
            log("› 写入密码异常: " + e);
            return false;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    /**
     * 把密码写进数据库：库被占用时自动重试，密码被判定太弱时自动换随机强密码。
     * 返回 false 表示失败（调用方应中止启动）。
     */
    private static boolean syncPassword(Context ctx, String bin, File db, Prefs prefs, int gen) throws Exception {
        log("› 同步管理员密码到数据库");
        int r = applyPasswordWithRetry(ctx, bin, db, prefs, gen);
        if (stale(gen)) return false;

        if (r == 1) {
            log("› 密码写入被 CLI 的强度校验拒绝，且绕过路径也失败");
            failTerminal(ctx, "密码写入失败，请查看运行日志");
            return false;
        }
        if (r == 0) {
            prefs.setPasswordDirty(false);
            log("› 密码已同步");
            return true;
        }
        failTerminal(ctx, "密码同步失败：数据库被占用，已重试 5 次，请点「停止」再「启动」");
        return false;
    }

    /** bbolt 被别的进程占着时会立刻报 timeout；这种情况自动重试，直到锁释放。 */
    private static int applyPasswordWithRetry(Context ctx, String bin, File db, Prefs prefs, int gen)
            throws Exception {
        for (int i = 1; i <= 5; i++) {
            if (stale(gen)) return 2;
            int r = applyPassword(ctx, bin, db, prefs);
            if (r != 2) return r;
            if (!lastExecOutput.contains("timeout")) return r;
            log("› 数据库被占用（timeout），第 " + i + "/5 次重试…");
            Thread.sleep(800);
        }
        return 2;
    }

    /**
     * 用数据库副本试跑一次 users update，权威判断 filebrowser 会不会接受这个密码。
     * 返回 null 表示通过，否则返回给用户看的原因。
     */
    public static String checkPassword(Context ctx, String bin, File db, String user, String pw) {
        if (pw == null || pw.isEmpty()) return null;
        File tmp = new File(ctx.getCacheDir(), "pwcheck.db");
        try {
            if (!db.exists()) return null;
            java.nio.file.Files.copy(db.toPath(), tmp.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            execOnce(ctx, bin, new String[]{
                    "users", "update", user, "--password", pw, "-d", tmp.getPath()
            }, "check");
            String out = lastExecOutput;
            if (out.contains("too easy")) {
                return "filebrowser 认为这个密码太容易被猜到（常见密码），换一个更特别的";
            }
            if (out.contains("shorter than") || out.contains("Password must be")) {
                return "filebrowser 要求密码至少 12 位";
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    /** 服务刚起来时用真实凭据打一次 /api/login，密码不一致就自动修复一次。 */
    private static void verifyLogin(final Context ctx, final Prefs prefs) {
        Thread t = new Thread(() -> {
            java.net.HttpURLConnection c = null;
            try {
                java.net.URL u = new java.net.URL("http://127.0.0.1:" + prefs.port() + "/api/login");
                c = (java.net.HttpURLConnection) u.openConnection();
                c.setRequestMethod("POST");
                c.setConnectTimeout(3000);
                c.setReadTimeout(3000);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                String body = "{\"username\":" + org.json.JSONObject.quote(prefs.adminUser())
                        + ",\"password\":" + org.json.JSONObject.quote(prefs.adminPassword()) + "}";
                try (java.io.OutputStream os = c.getOutputStream()) {
                    os.write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                int code = c.getResponseCode();
                if (code == 200) {
                    log("› 登录自检通过");
                    loginRepairs = 0;
                    return;
                }

                log("› 登录自检失败（HTTP " + code + "），数据库里的密码与应用记录不一致");
                if (loginRepairs < 2) {
                    loginRepairs++;
                    prefs.setPasswordDirty(true);
                    log("› 自动修复：用应用内的密码覆盖数据库，然后重启服务（第 " + loginRepairs + " 次）");
                    Intent i = new Intent(ctx, ServerService.class)
                            .setAction(ServerService.ACTION_RESTART);
                    ctx.startService(i);
                } else {
                    log("› 自动修复未成功，请到「设置」里重置管理员密码");
                    CrashDump.write(ctx, "fbgui-login-" + CrashDump.stamp() + ".txt",
                            "登录自检失败 HTTP " + code
                                    + "\n用户: " + prefs.adminUser()
                                    + "\n端口: " + prefs.port()
                                    + "\n密码长度: " + prefs.adminPassword().length()
                                    + "\n自动修复次数: " + loginRepairs
                                    + "\n\n处理: 打开「设置」→「重置管理员密码」。");
                }
            } catch (Exception e) {
                log("› 登录自检异常: " + e);
            } finally {
                if (c != null) c.disconnect();
            }
        }, "fb-verify");
        t.setDaemon(true);
        t.start();
    }

    /** Runs a short-lived helper command (config init / users add) and captures its output. */
    private static int execOnce(Context ctx, String bin, String[] args, String label) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(bin);
        for (String a : args) cmd.add(a);
        ProcessBuilder pb = newBuilder(ctx, cmd);
        final Process p = pb.start();

        // 输出必须在独立线程里读：数据库被占用时进程会一直卡着，主线程不能跟着挂住
        final StringBuilder captured = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) {
                    // bcrypt 哈希（$2a$/$2b$…）不进运行日志：日志会落盘到 Download，
                    // 不该把用户密码哈希一起带出去。哈希本身由调用方单独解析。
                    if (!line.trim().startsWith("$2")) log("[" + label + "] " + line);
                    captured.append(line).append('\n');
                }
            } catch (Exception ignored) {
            }
        }, "fb-exec-log");
        reader.setDaemon(true);
        reader.start();

        if (!p.waitFor(15, TimeUnit.SECONDS)) {
            log("[" + label + "] 超时 15 秒未结束，强制结束（数据库多半被占用）");
            p.destroyForcibly();
            lastExecOutput = captured.toString();
            return -1;
        }
        reader.join(1000);
        lastExecOutput = captured.toString();
        return p.exitValue();
    }
}
