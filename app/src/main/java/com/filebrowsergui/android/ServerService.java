package com.filebrowsergui.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

/** Keeps filebrowser alive as a foreground service and mirrors its state in a notification. */
public class ServerService extends Service {

    public static final String ACTION_START = "com.filebrowsergui.android.START";
    public static final String ACTION_STOP = "com.filebrowsergui.android.STOP";
    public static final String ACTION_RESTART = "com.filebrowsergui.android.RESTART";

    private static final String CHANNEL = "server";
    private static final int NOTIF_ID = 1001;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private String lastText = "";

    // 健康检查：内核进程活着但 HTTP 不通（被系统冻结 / 卡在 I/O / 内部死锁）时自愈。
    // 只能在线程里跑，主线程上做网络会直接抛 NetworkOnMainThreadException。
    private final java.util.concurrent.ExecutorService io =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean probing =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicInteger healthFails =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile long healCooldownUntil = 0L;
    private int ticks = 0;
    private long lastTickRealtime = 0L;
    private long startingSince = 0L;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            // 终态错误（端口被占用、内核缺失、多次崩溃后停止…）：不会再自动重试了。
            // 必须在这里收掉前台通知和唤醒锁，否则通知一直写着「正在重试」、
            // 1Hz 定时器和 PARTIAL_WAKE_LOCK 会一直挂着耗电，直到用户手动点停止。
            if (ServerCore.state() == ServerCore.State.ERROR && ServerCore.isTerminalError()) {
                ServerCore.logLine("· 已进入终态错误，停止前台服务并释放唤醒锁");
                stopTicker();
                releaseWakeLock();
                stopForeground(true);
                stopSelf();
                return;
            }
            long now = SystemClock.elapsedRealtime();
            // 心跳断档 = 整个进程被系统冻结过（冻结期间主线程一行都不跑）。
            // 这是唯一能从应用侧确认"被冻结"而不是"服务器自己卡住"的证据。
            if (lastTickRealtime > 0 && now - lastTickRealtime > 20_000L) {
                reportFreeze((now - lastTickRealtime) / 1000L);
            }
            lastTickRealtime = now;

            // 「启动中」不该无限期挂着：内核不吭声、或进程被冻在半路，
            // 都会让状态卡在 STARTING，UI 还假装在启动。
            if (ServerCore.state() == ServerCore.State.STARTING) {
                if (startingSince == 0L) startingSince = now;
                else if (now - startingSince > 30_000L) {
                    startingSince = 0L;
                    // 先在后台确认一次 /health：刚解冻时内核可能正好活过来了，别误杀
                    final int port = new Prefs(ServerService.this).port();
                    io.execute(() -> {
                        if (ServerCore.state() != ServerCore.State.STARTING) return;
                        if (healthOk(port)) return;
                        ServerCore.abortStart(ServerService.this, "启动超时（30 秒没有就绪）："
                                + (ServerCore.childAlive() ? "内核进程在但不响应" : "内核进程没有起来")
                                + "。日志已写入 Download/fbgui-error-*.txt");
                    });
                }
            } else {
                startingSince = 0L;
            }
            updateNotification();
            if (++ticks % 5 == 0) startProbe();
            handler.postDelayed(this, 1000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        ServerCore.logLine("· 前台服务已创建");
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        ServerCore.logLine("· 任务被移除，服务保留（stopWithTask=false）");
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            ServerCore.stop(this);
            stopTicker();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_RESTART.equals(action)) {
            // 重启分支以前不进前台：如果这时服务已经不是前台状态，
            // 进程会被判成 cached，随后的 start() 跑在冻结边缘。
            startInForeground();
            acquireWakeLock();
            ServerCore.stop(this);
            handler.postDelayed(() -> ServerCore.start(ServerService.this), 1500);
            return START_STICKY;
        }
        startInForeground();
        acquireWakeLock();
        ServerCore.start(this);
        startTicker();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        // 终态错误后由 ticker 主动 stopSelf 的情况，不属于「被系统回收」，
        // 不要写那份会误导人的 fbgui-service-destroyed.txt（终态日志已经落盘）。
        if (!ServerCore.isTerminalError()) {
            ServerCore.logLine("· 前台服务被销毁（系统回收或进程即将退出）");
            try {
                CrashDump.write(this, "fbgui-service-destroyed.txt",
                        "时间: " + CrashDump.stamp() + "\n"
                                + "前台服务被销毁。若此后浏览器访问一直无响应，说明是系统停掉了服务。\n"
                                + "服务状态: " + ServerCore.state() + "\n"
                                + "内核进程: " + (ServerCore.childAlive() ? "存活（成了孤儿）" : "已退出") + "\n"
                                + "通知权限: " + (notificationsEnabled() ? "已允许" : "被关闭") + "\n");
            } catch (Throwable ignored) {
            }
        }
        stopTicker();
        releaseWakeLock();
        io.shutdownNow();
        super.onDestroy();
    }

    /**
     * 主线程心跳断档超过 20 秒：系统把进程冻结过。
     * 把当时的状态写进 Download（Termux 能读），并立刻把前台服务重新挂起来。
     */
    private void reportFreeze(long seconds) {
        ServerCore.noteFreeze(seconds);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean powerSave = pm != null && pm.isPowerSaveMode();
        boolean screenOn = pm != null && pm.isInteractive();
        android.os.BatteryManager bm = (android.os.BatteryManager) getSystemService(BATTERY_SERVICE);
        int battery = bm == null ? -1 : bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);

        String report = "时间: " + CrashDump.stamp() + "\n"
                + "系统冻结了进程约 " + seconds + " 秒（主线程心跳断档）。\n"
                + "冻结期间浏览器里的请求会全部挂起，切回 App 才恢复。\n"
                + "服务状态: " + ServerCore.state() + "\n"
                + "内核进程: " + (ServerCore.childAlive() ? "存活" : "已退出") + "\n"
                + "通知权限: " + (notificationsEnabled() ? "已允许" : "被关闭") + "\n"
                + "电池白名单: " + (batteryExempt() ? "已加入" : "未加入") + "\n"
                + "省电模式: " + (powerSave ? "开" : "关") + "\n"
                + "屏幕: " + (screenOn ? "亮" : "灭") + "\n"
                + "电量: " + (battery >= 0 ? battery + "%" : "未知") + "\n\n"
                + "—— 运行日志 ——\n" + ServerCore.logText();
        ServerCore.logLine("· 检测到系统冻结：约 " + seconds + " 秒没有心跳（通知权限="
                + (notificationsEnabled() ? "有" : "无") + "，电池白名单=" + (batteryExempt() ? "有" : "无")
                + "，省电模式=" + (powerSave ? "开" : "关") + "）");
        CrashDump.write(this, "fbgui-freeze.txt", report);
        if (ServerCore.state() == ServerCore.State.RUNNING) {
            startInForeground();
            acquireWakeLock();
        }
    }

    private boolean notificationsEnabled() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    private boolean batteryExempt() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    /** 每 5 秒探一次 /health；上一轮还没结束时跳过，避免任务堆积。 */
    private void startProbe() {
        if (!probing.compareAndSet(false, true)) return;
        io.execute(() -> {
            try {
                probe();
            } catch (Throwable ignored) {
            } finally {
                probing.set(false);
            }
        });
    }

    private void probe() {
        if (ServerCore.state() != ServerCore.State.RUNNING) {
            healthFails.set(0);
            return;
        }
        if (System.currentTimeMillis() < healCooldownUntil) return;
        int port = new Prefs(this).port();
        if (healthOk(port)) {
            healthFails.set(0);
            return;
        }
        int n = healthFails.incrementAndGet();
        ServerCore.logLine("› 健康检查失败（第 " + n + " 次，端口 " + port + " 无响应）");
        if (n < 3) return;
        healthFails.set(0);
        healCooldownUntil = System.currentTimeMillis() + 60_000L;   // 别在 1 分钟内反复重启
        ServerCore.restartHung(this);
    }

    /** 只要收到合法的 HTTP 状态码就算活着（/health 返回 200）。 */
    private boolean healthOk(int port) {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(
                    "http://127.0.0.1:" + port + "/health").openConnection();
            c.setConnectTimeout(1500);
            c.setReadTimeout(2000);
            c.setUseCaches(false);
            c.setRequestProperty("Connection", "close");
            return c.getResponseCode() > 0;
        } catch (Throwable e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, ServerService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_server)
                .setContentIntent(openPi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, getString(R.string.notif_stop), stopPi).build())
                .build();
    }

    /** 通知正文只反映真实状态：重挂前台服务时不能拿「启动中」盖住已经跑起来的状态。 */
    private String currentText() {
        Prefs prefs = new Prefs(this);
        switch (ServerCore.state()) {
            case RUNNING:
                return ServerCore.host(this) + ":" + prefs.port() + " · " + getString(R.string.status_running);
            case STARTING:
                return getString(R.string.status_starting);
            case ERROR:
                return getString(R.string.status_error);
            default:
                return getString(R.string.status_stopped);
        }
    }

    private void startInForeground() {
        String text = currentText();
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
        // 记住真正贴出去的文字：否则 updateNotification 会以为「没变化」而不再刷新，
        // 通知就会永远停在重挂那一刻的「启动中…」。
        lastText = text;
    }

    private void updateNotification() {
        String text = currentText();
        if (text.equals(lastText)) return;
        lastText = text;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
    }

    private void startTicker() {
        handler.removeCallbacks(ticker);
        lastTickRealtime = SystemClock.elapsedRealtime();   // 给冻结检测一个基准
        handler.post(ticker);
    }

    private void stopTicker() {
        handler.removeCallbacks(ticker);
    }

    private void acquireWakeLock() {
        if (wakeLock != null) return;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fbgui:server");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }
}
