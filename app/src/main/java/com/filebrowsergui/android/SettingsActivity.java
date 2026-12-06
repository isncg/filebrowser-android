package com.filebrowsergui.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.Switch;
import android.widget.Toast;

import java.io.File;
import java.util.Arrays;

public class SettingsActivity extends Activity {

    private Prefs prefs;
    private EditText portInput, rootInput, adminUserInput, adminPassInput;
    private RadioButton bindLocal, bindLan;
    private Switch swThumbs, swAutostart;
    /** 当前打开的目录选择对话框；进下一级时先关掉旧的，避免叠窗。 */
    private AlertDialog dirDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        prefs = new Prefs(this);

        portInput = findViewById(R.id.portInput);
        rootInput = findViewById(R.id.rootInput);
        adminUserInput = findViewById(R.id.adminUserInput);
        adminPassInput = findViewById(R.id.adminPassInput);
        bindLocal = findViewById(R.id.bindLocal);
        bindLan = findViewById(R.id.bindLan);
        swThumbs = findViewById(R.id.swThumbs);
        swAutostart = findViewById(R.id.swAutostart);
        Button pick = findViewById(R.id.btnPickRoot);
        Button save = findViewById(R.id.btnSave);

        portInput.setText(String.valueOf(prefs.port()));
        rootInput.setText(prefs.rootDir());
        adminUserInput.setText(prefs.adminUser());
        adminUserInput.setEnabled(false);
        (prefs.bindLan() ? bindLan : bindLocal).setChecked(true);
        swThumbs.setChecked(prefs.thumbnails());
        swAutostart.setChecked(prefs.autostart());
        if (!prefs.adminPassword().isEmpty()) {
            adminPassInput.setHint("已设置，留空表示不修改");
        }

        pick.setOnClickListener(v -> pickDirectory());

        save.setOnClickListener(v -> save());
        findViewById(R.id.btnResetPass).setOnClickListener(v -> resetPassword());
        findViewById(R.id.btnKeepAlive).setOnClickListener(v -> KeepAlive.openBackgroundSettings(this));
    }

    /** 生成一个全新的随机密码并立刻写入（服务在跑就从服务内部重启后应用）。 */
    private void resetPassword() {
        final String pw = Passwords.generate();
        prefs.setAdminPassword(pw);
        prefs.setPasswordDirty(true);
        adminPassInput.setText(pw);

        boolean active = ServerCore.isActive();
        if (active) {
            startService(new Intent(this, ServerService.class).setAction(ServerService.ACTION_RESTART));
        }

        new AlertDialog.Builder(this)
                .setTitle("新的管理员密码")
                .setMessage("用户名：" + prefs.adminUser() + "\n密码：" + pw
                        + (active ? "\n\n服务正在用新密码重启。" : "\n\n下次启动服务时生效。"))
                .setPositiveButton("复制", (d, w) -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("fbgui", pw));
                        Toast.makeText(this, R.string.copied_pass, Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /**
     * 内置目录选择器：直接走文件路径，不调用系统的 ACTION_OPEN_DOCUMENT_TREE。
     * 系统选择器会拒绝 Download、内部存储根目录、Android/data 等位置并提示「为保护隐私请选择其它目录」，
     * 而本应用已有「所有文件访问权限」，这些目录本身是可以读的，没必要受那个限制。
     */
    private void pickDirectory() {
        if (!StorageUtil.hasAllFilesAccess()) {
            new AlertDialog.Builder(this)
                    .setTitle("需要「所有文件访问权限」")
                    .setMessage("内置选择器要能列出整块存储，请先授予「所有文件访问权限」。不授权时也可以直接在输入框里填路径。")
                    .setPositiveButton("去授权", (d, w) -> openAllFilesSettings())
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        File start = new File(rootInput.getText().toString().trim());
        if (!start.isDirectory()) start = new File(Prefs.DEFAULT_ROOT);
        showDirPicker(start);
    }

    private void openAllFilesSettings() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    android.net.Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            } catch (Exception ignored) {
            }
        }
    }

    private void showDirPicker(final File dir) {
        if (dirDialog != null && dirDialog.isShowing()) dirDialog.dismiss();
        // 大目录（比如 Android/）列一次可能要几百毫秒，放后台线程，别卡住界面
        new Thread(() -> {
            final File[] children = dir.listFiles(File::isDirectory);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                buildDirDialog(dir, children);
            });
        }, "dir-picker").start();
    }

    private void buildDirDialog(final File dir, final File[] children) {
        if (children == null) {
            Toast.makeText(this, "无法读取 " + dir.getAbsolutePath() + "（可能被系统限制）", Toast.LENGTH_SHORT).show();
            return;
        }
        Arrays.sort(children, (a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        final File parent = dir.getParentFile();
        final int offset = parent == null ? 0 : 1;
        String[] names = new String[children.length + offset];
        if (parent != null) names[0] = "… 上一级";
        for (int i = 0; i < children.length; i++) names[i + offset] = children[i].getName() + "/";

        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle(dir.getAbsolutePath() + "（" + children.length + " 个子目录）")
                .setPositiveButton("选择此目录", (d, w) -> {
                    rootInput.setText(dir.getAbsolutePath());
                    Toast.makeText(this, "已选择：" + dir.getAbsolutePath(), Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null);
        if (parent != null) b.setNeutralButton("上一级", (d, w) -> showDirPicker(parent));
        if (names.length == 0) {
            b.setMessage("这里没有子目录，可直接点「选择此目录」。");
        } else {
            b.setItems(names, (d, which) -> {
                if (parent != null && which == 0) showDirPicker(parent);
                else showDirPicker(children[which - offset]);
            });
        }
        dirDialog = b.show();
    }

    private void save() {
        int port;
        try {
            port = Integer.parseInt(portInput.getText().toString().trim());
        } catch (Exception e) {
            port = -1;
        }
        if (port < 1024 || port > 65535) {
            Toast.makeText(this, R.string.settings_err_port, Toast.LENGTH_SHORT).show();
            return;
        }
        String root = rootInput.getText().toString().trim();
        if (root.isEmpty()) root = Prefs.DEFAULT_ROOT;
        File rootDir = new File(root);
        if (!rootDir.isDirectory() || !rootDir.canRead()) {
            Toast.makeText(this, "根目录不存在或不可读：" + root, Toast.LENGTH_LONG).show();
            return;
        }

        String pw = adminPassInput.getText().toString();
        // 不做强度校验：任何非空密码都会直接写入数据库（filebrowser 的常见密码黑名单已被绕过）

        boolean wasActive = ServerCore.isActive();
        prefs.setPort(port);
        prefs.setRootDir(root);
        prefs.setBindLan(bindLan.isChecked());
        prefs.setThumbnails(swThumbs.isChecked());
        prefs.setAutostart(swAutostart.isChecked());
        if (!pw.isEmpty()) {
            prefs.setAdminPassword(pw);
            prefs.setPasswordDirty(true);
        }

        Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show();

        if (wasActive) {
            startService(new Intent(this, ServerService.class).setAction(ServerService.ACTION_RESTART));
        }
        if (!pw.isEmpty() && !wasActive) {
            new AlertDialog.Builder(this)
                    .setTitle("密码已记录")
                    .setMessage("下次启动服务时会写入 filebrowser。")
                    .setPositiveButton("好", null)
                    .show();
        }
        finish();
    }
}
