package com.filebrowsergui.android;

import android.app.Application;
import android.content.Context;
import android.content.Intent;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Installs a global crash catcher that shows and persists the stack trace. */
public class App extends Application {

    public static final String CRASH_TEXT = "crash_text";

    /** Last startup stage reached; useful when the trace alone is not enough. */
    private static volatile String stage = "Application.onCreate";

    @Override
    public void onCreate() {
        super.onCreate();
        final Context ctx = this;
        stage = "Application.onCreate done";
        CrashDump.write(ctx, "fbgui-start.txt",
                header() + "\n启动标记写入成功：Application.onCreate 已执行。\n");

        Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> {
            String trace = describe(ex);
            CrashDump.write(ctx, "fbgui-crash-" + CrashDump.stamp() + ".txt", trace);
            try {
                Intent i = new Intent(ctx, CrashActivity.class);
                i.putExtra(CRASH_TEXT, trace);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                ctx.startActivity(i);
            } catch (Throwable ignored) {
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
            }
            android.os.Process.killProcess(android.os.Process.myPid());
            System.exit(10);
        });
    }

    public static void stage(String s) {
        stage = s;
    }

    public static String header() {
        String abi = android.os.Build.SUPPORTED_ABIS.length > 0
                ? android.os.Build.SUPPORTED_ABIS[0] : "?";
        return "时间: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())
                + "\n设备: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " / Android " + android.os.Build.VERSION.RELEASE
                + " (API " + android.os.Build.VERSION.SDK_INT + ")"
                + "\nABI: " + abi;
    }

    public static String describe(Throwable ex) {
        StringWriter sw = new StringWriter();
        sw.write(header());
        sw.write("\n最后阶段: " + stage + "\n\n");
        ex.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    public static void save(Context ctx, String text) {
        CrashDump.write(ctx, "fbgui-crash-" + CrashDump.stamp() + ".txt", text);
    }
}
