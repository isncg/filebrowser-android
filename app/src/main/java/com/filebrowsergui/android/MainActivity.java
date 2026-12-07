package com.filebrowsergui.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

public class MainActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Prefs prefs;
    private View statusDot;
    private TextView statusText, uptimeText, urlText, peerText;
    private TextView valueRoot, permHint;
    private TextView accountUser, accountPass;
    private Button btnToggle, btnOpen, btnTogglePass;
    private boolean passVisible = false;
    private static boolean notifWarned = false;
    /** 电池 / 通知类对话框已经弹过，本次 resume 不要再叠一个冻结提示。 */
    private boolean restrictionsDialogShown = false;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            // 刷新本身抛异常不能中断这条链，否则界面会一直停在上一次的内容，直到手动重进
            try {
                refresh();
            } catch (Throwable t) {
                App.stage("refresh failed: " + App.describe(t));
            }
            ui.postDelayed(this, 700);
        }
    };

    /** 网络切换（蜂窝 ↔ WiFi、开热点）时立刻刷新地址，不用等下一个 tick 或手动重进页面。 */
    private ConnectivityManager.NetworkCallback netCallback;

    private void watchNetworks() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null || netCallback != null) return;
            netCallback = new ConnectivityManager.NetworkCallback() {
                private void poke() {
                    ui.post(() -> {
                        if (!isFinishing() && !isDestroyed()) refresh();
                    });
                }
                @Override public void onAvailable(Network network) { poke(); }
                @Override public void onLost(Network network) { poke(); }
                @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) { poke(); }
            };
            cm.registerDefaultNetworkCallback(netCallback);
        } catch (Exception ignored) {
        }
    }

    private void unwatchNetworks() {
        if (netCallback == null) return;
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm != null) cm.unregisterNetworkCallback(netCallback);
        } catch (Exception ignored) {
        }
        netCallback = null;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 从快捷开关/设置页回来时也刷一次：有些 ROM 在这种情况下不会走 onResume
        if (hasFocus) refresh();
    }

    @Override
    protected void onDestroy() {
        unwatchNetworks();
        ui.removeCallbacks(tick);
        super.onDestroy();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            buildUi();
            watchNetworks();
        } catch (Throwable t) {
            String trace = App.describe(t);
            App.save(this, trace);
            startActivity(new Intent(this, CrashActivity.class).putExtra(App.CRASH_TEXT, trace));
            finish();
        }
    }

    private void buildUi() {
        App.stage("inflate layout");
        setContentView(R.layout.activity_main);
        App.stage("layout inflated");
        prefs = new Prefs(this);

        statusDot = findViewById(R.id.statusDot);
        statusText = findViewById(R.id.statusText);
        uptimeText = findViewById(R.id.uptimeText);
        urlText = findViewById(R.id.urlText);
        peerText = findViewById(R.id.peerText);
        valueRoot = findViewById(R.id.valueRoot);
        permHint = findViewById(R.id.permHint);
        btnToggle = findViewById(R.id.btnToggle);
        btnOpen = findViewById(R.id.btnOpen);
        accountUser = findViewById(R.id.accountUser);
        accountPass = findViewById(R.id.accountPass);
        btnTogglePass = findViewById(R.id.btnTogglePass);

        btnToggle.setOnClickListener(v -> onToggle());
        btnOpen.setOnClickListener(v -> openInBrowser());
        // 点地址复制 URL（局域网模式下直接发给别的设备），点根目录复制路径
        urlText.setOnClickListener(v ->
                copyToClipboard(urlText.getText().toString(), getString(R.string.copied_url)));
        valueRoot.setOnClickListener(v ->
                copyToClipboard(prefs.rootDir(), getString(R.string.copied_root)));
        findViewById(R.id.btnCopyUser).setOnClickListener(v ->
                copyToClipboard(prefs.adminUser(), getString(R.string.copied_user)));
        findViewById(R.id.btnCopyPass).setOnClickListener(v -> {
            String pw = prefs.adminPassword();
            if (pw.isEmpty()) {
                Toast.makeText(this, R.string.pass_unknown, Toast.LENGTH_SHORT).show();
            } else {
                copyToClipboard(pw, getString(R.string.copied_pass));
            }
        });
        btnTogglePass.setOnClickListener(v -> {
            passVisible = !passVisible;
            refreshAccount();
        });
        findViewById(R.id.btnSettings).setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));
        findViewById(R.id.btnLog).setOnClickListener(v ->
                startActivity(new Intent(this, LogActivity.class)));
        permHint.setOnClickListener(v -> askAllFiles());

        requestNotificationPermission();
        showVersion();
        App.stage("MainActivity ready");
    }

    /** 页脚显示 versionName(versionCode)，与 version.properties 一致。 */
    private void showVersion() {
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            String text = getString(R.string.footer)
                    + "\n\n版本 " + info.versionName + " (" + info.versionCode + ")";
            ((TextView) findViewById(R.id.footerText)).setText(text);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        reArmService();
        ui.removeCallbacks(tick);
        ui.post(tick);
        ui.postDelayed(this::checkBackgroundRestrictions, 600);
        ui.postDelayed(this::showFreezeNoticeIfAny, 900);
    }

    /**
     * 系统冻结过后台服务时提示一次。冻结期间进程完全不执行，浏览器请求全部挂起，
     * 表现出来就是「点目录没反应，切回 App 再回来才刷新」。
     */
    private void showFreezeNoticeIfAny() {
        if (isFinishing() || restrictionsDialogShown || prefs == null) return;
        long at = ServerCore.lastFreezeAt();
        if (at == 0L || at <= prefs.freezeNoticeAt()) return;
        prefs.setFreezeNoticeAt(at);
        new AlertDialog.Builder(this)
                .setTitle("后台服务被系统冻结过")
                .setMessage("系统把本应用冻结了约 " + ServerCore.lastFreezeSeconds() + " 秒。"
                        + "冻结期间浏览器里的请求会一直转圈，切回 App 才恢复——这是系统的后台限制，"
                        + "不是服务本身出错。\n\n"
                        + "要彻底解决，请在系统设置里允许本应用「自启动 / 后台运行」，"
                        + "并允许忽略电池优化。")
                .setPositiveButton(R.string.keepalive_vendor, (d, w) -> KeepAlive.openBackgroundSettings(this))
                .setNegativeButton("知道了", null)
                .show();
    }

    /**
     * 系统（尤其是国产 ROM）会在后台把服务停掉、再把整个进程冻结，连子进程一起冻住，
     * 表现就是浏览器一直转圈。回到前台时把前台服务重新挂起来——幂等，服务已在跑就只刷新通知。
     */
    private void reArmService() {
        ServerCore.State st = ServerCore.state();
        if (st != ServerCore.State.RUNNING && st != ServerCore.State.STARTING) return;
        Intent i = new Intent(this, ServerService.class).setAction(ServerService.ACTION_START);
        startForegroundServiceCompat(i);
    }

    /** 通知被关 / 未加入电池优化白名单时，给出一次性的说明（这两件事都会导致后台被冻结）。 */
    private void checkBackgroundRestrictions() {
        if (isFinishing() || ServerCore.state() != ServerCore.State.RUNNING) return;

        if (!notificationsEnabled()) {
            if (notifWarned) return;
            notifWarned = true;
            restrictionsDialogShown = true;
            new AlertDialog.Builder(this)
                    .setTitle(R.string.notif_off_title)
                    .setMessage(R.string.notif_off_msg)
                    .setPositiveButton(R.string.keepalive_open, (d, w) -> {
                        try {
                            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                            startActivity(i);
                        } catch (Exception ignored) {
                        }
                    })
                    .setNegativeButton(R.string.keepalive_later, null)
                    .show();
            return;
        }
        if (batteryExempt() || prefs.keepAliveAsked()) return;
        prefs.setKeepAliveAsked(true);
        restrictionsDialogShown = true;
        new AlertDialog.Builder(this)
                .setTitle(R.string.keepalive_title)
                .setMessage(R.string.keepalive_msg)
                .setPositiveButton(R.string.keepalive_vendor, (d, w) -> KeepAlive.openBackgroundSettings(this))
                .setNeutralButton(R.string.keepalive_battery, (d, w) -> askBatteryExemption())
                .setNegativeButton(R.string.keepalive_later, null)
                .show();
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

    private void askBatteryExemption() {
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tick);
        super.onPause();
    }

    private void onToggle() {
        if (ServerCore.isActive()) {
            Intent i = new Intent(this, ServerService.class).setAction(ServerService.ACTION_STOP);
            startService(i);
            return;
        }
        if (!StorageUtil.hasAllFilesAccess() && prefs.rootDir().startsWith("/storage/")) {
            askAllFiles();
            return;
        }
        File db = new File(getFilesDir(), "filebrowser.db");
        if (!db.exists() && prefs.adminPassword().isEmpty()) {
            String pw = Passwords.generate();
            prefs.setAdminPassword(pw);
            prefs.setPasswordDirty(false);
            showPasswordDialog(pw);
        }
        Intent i = new Intent(this, ServerService.class).setAction(ServerService.ACTION_START);
        startForegroundServiceCompat(i);
    }

    /**
     * 用系统浏览器打开 filebrowser 网页。App 不再内嵌 WebView：浏览、预览、下载
     * 全部交给浏览器和系统自带的查看器处理。顺手把管理员密码放进剪贴板，登录时直接粘贴。
     */
    private void openInBrowser() {
        if (ServerCore.state() != ServerCore.State.RUNNING) {
            Toast.makeText(this, R.string.status_stopped, Toast.LENGTH_SHORT).show();
            return;
        }
        String pw = prefs.adminPassword();
        if (!pw.isEmpty()) {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("fbgui-pass", pw));
        }
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(ServerCore.url(this)));
        try {
            startActivity(i);
            Toast.makeText(this,
                    pw.isEmpty() ? R.string.browser_opened_nopw : R.string.browser_opened,
                    Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, R.string.browser_missing, Toast.LENGTH_LONG).show();
        }
    }

    private void startForegroundServiceCompat(Intent i) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(i);
        } else {
            startService(i);
        }
    }

    private void refresh() {
        if (prefs == null) return;
        ServerCore.State st = ServerCore.state();

        switch (st) {
            case RUNNING:
                statusDot.setBackgroundResource(R.drawable.dot_on);
                statusText.setText(R.string.status_running);
                btnToggle.setText(R.string.action_stop);
                btnOpen.setEnabled(true);
                btnOpen.setAlpha(1f);
                break;
            case STARTING:
                statusDot.setBackgroundResource(R.drawable.dot_busy);
                statusText.setText(R.string.status_starting);
                btnToggle.setText(R.string.action_stop);
                btnOpen.setEnabled(false);
                btnOpen.setAlpha(0.5f);
                break;
            case ERROR:
                statusDot.setBackgroundResource(R.drawable.dot_busy);
                statusText.setText(R.string.status_error);
                btnToggle.setText(R.string.action_start);
                btnOpen.setEnabled(false);
                btnOpen.setAlpha(0.5f);
                break;
            default:
                statusDot.setBackgroundResource(R.drawable.dot_off);
                statusText.setText(R.string.status_stopped);
                btnToggle.setText(R.string.action_start);
                btnOpen.setEnabled(false);
                btnOpen.setAlpha(0.5f);
        }

        // 地址块：URL 本身已经带着 IP 和端口，根目录就贴在它下面，不再单列这两项
        urlText.setText(ServerCore.url(this));
        urlText.setTextColor(st == ServerCore.State.ERROR ? 0xFF8A9099 : 0xFF93C5FD);
        valueRoot.setText(getString(R.string.label_root) + "  " + prefs.rootDir());

        if (st == ServerCore.State.RUNNING && ServerCore.startedAt() > 0) {
            long mins = Math.max(0, (System.currentTimeMillis() - ServerCore.startedAt()) / 60000L);
            uptimeText.setText(mins < 1 ? "刚刚启动" : ("已运行 " + mins + " 分钟"));
        } else {
            uptimeText.setText("");
        }

        // 提示行：出错时优先讲原因，其余时候说明别的设备怎么用这个地址
        if (st == ServerCore.State.ERROR) {
            String err = ServerCore.lastError();
            if (err == null || err.isEmpty() || "null".equals(err)) {
                err = getString(R.string.status_error);
            }
            peerText.setTextColor(0xFFF87171);
            peerText.setText(getString(R.string.start_failed, err));
        } else {
            peerText.setTextColor(0xFF6E757D);
            if (prefs.bindLan()) {
                String ifaces = StorageUtil.ifaceSummary();
                if (ifaces.isEmpty()) {
                    peerText.setText(R.string.peer_lan_none);
                } else if (StorageUtil.lanIp() != null) {
                    peerText.setText(getString(R.string.peer_lan_ready, ifaces));
                } else {
                    peerText.setText(getString(R.string.peer_lan_cellular,
                            StorageUtil.networkLabel(this), ifaces));
                }
            } else {
                peerText.setText(R.string.peer_local);
            }
        }

        if (StorageUtil.hasAllFilesAccess()) {
            permHint.setText(R.string.perm_ok);
            permHint.setTextColor(0xFF6E757D);
        } else {
            permHint.setText(R.string.perm_missing);
            permHint.setTextColor(0xFFFBBF24);
        }

        refreshAccount();
    }

    /** 账号卡片：用户名始终显示，密码默认打码，可切换显示。 */
    private void refreshAccount() {
        String user = prefs.adminUser();
        String pw = prefs.adminPassword();

        accountUser.setText(user);
        if (pw.isEmpty()) {
            accountPass.setText(R.string.pass_unknown);
            accountPass.setTextColor(0xFF6E757D);
        } else if (passVisible) {
            accountPass.setText(pw);
            accountPass.setTextColor(0xFFE8EAED);
        } else {
            StringBuilder dots = new StringBuilder();
            for (int i = 0; i < Math.min(pw.length(), 16); i++) dots.append('•');
            accountPass.setText(dots.toString());
            accountPass.setTextColor(0xFFE8EAED);
        }
        btnTogglePass.setText(passVisible ? R.string.action_hide : R.string.action_show);
    }

    private void copyToClipboard(String text, String toast) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null) return;
        cm.setPrimaryClip(ClipData.newPlainText("fbgui", text));
        Toast.makeText(this, toast, Toast.LENGTH_SHORT).show();
    }

    private void showPasswordDialog(String pw) {
        final String both = getString(R.string.account_title) + "\n"
                + "用户名：" + prefs.adminUser() + "\n密码：" + pw;
        new AlertDialog.Builder(this)
                .setTitle("已生成管理员密码")
                .setMessage("用户名：" + prefs.adminUser() + "\n密码：" + pw
                        + "\n\n请记下，登录网页界面需要它。主页「管理员账号」卡片里可以随时查看和复制，也能在「设置」里修改。")
                .setPositiveButton("复制账号和密码", (d, w) ->
                        copyToClipboard(both, getString(R.string.copied_both)))
                .setNegativeButton("知道了", null)
                .show();
    }

    private void askAllFiles() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, 7);
            }
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 9);
        }
    }
}
