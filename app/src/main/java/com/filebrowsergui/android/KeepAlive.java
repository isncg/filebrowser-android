package com.filebrowsergui.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.widget.Toast;

/**
 * 国产 ROM（尤其 vivo / iQOO）有自家的一套「后台冻结」，会把带前台服务的应用也冻住：
 * 冻结期间进程一行代码都不跑，浏览器发过来的请求全部挂起，切回 App 才恢复。
 * 系统标准接口里没有能挡住它的开关，只能把用户送到厂商的「自启动 / 后台运行」白名单页。
 *
 * 这些页面都没有公开的 action，只能按已知组件名逐个试：打不开就换下一个，
 * 全部失败退到系统「应用信息」页，再不行给一段手动路径。
 */
final class KeepAlive {

    private static final String[][] VENDOR_PAGES = {
            // vivo / iQOO（Funtouch / OriginOS）：i 管家 · 自启动管理
            {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
            {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.PurviewTabActivity"},
            // iQOO 老机型：安全中心 · 后台白名单
            {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"},
            {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
            // 华为 / 荣耀
            {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
            {"com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
            // 小米 / 红米
            {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
            // OPPO / 一加 / realme
            {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
            {"com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"},
    };

    private KeepAlive() {
    }

    /** 打开厂商「自启动 / 后台运行」页；都不存在时退到系统应用信息页。 */
    static void openBackgroundSettings(Context ctx) {
        for (String[] page : VENDOR_PAGES) {
            Intent i = new Intent().setComponent(new ComponentName(page[0], page[1]));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                ctx.startActivity(i);
                toast(ctx, "在列表里允许「文件浏览器」自启动 / 后台运行");
                return;
            } catch (Throwable ignored) {
                // 这台机型没有这个页面，换成下一个候选
            }
        }
        try {
            ctx.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + ctx.getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            toast(ctx, "请在本应用的「电池 / 后台运行」里允许后台活动");
            return;
        } catch (Throwable ignored) {
        }
        toast(ctx, "打不开系统设置，请手动到「设置 → 应用 → 文件浏览器 → 电池」里允许后台运行");
    }

    private static void toast(Context ctx, String msg) {
        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show();
    }
}
