package com.filebrowsergui.android;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Environment;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class StorageUtil {

    private StorageUtil() {}

    public static boolean hasAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return true;
    }

    /**
     * 第一块可被局域网访问的网卡地址（WiFi / 热点 / 网线），没有就返回 null。
     * 蜂窝（rmnet）不算：它在运营商 NAT 后面，别的设备访问不到。
     */
    public static String lanIp() {
        String fallback = null;
        for (Addr a : ipv4All()) {
            if (isCellular(a.iface) || isPseudo(a.iface)) continue;
            if (isShareable(a.iface)) return a.ip;
            if (fallback == null) fallback = a.ip;
        }
        return fallback;
    }

    /**
     * 绑定 0.0.0.0 时展示的地址：网卡实际获得的 IPv4。
     * WiFi/热点/网线优先，其次任意真实网卡（包括 5G 蜂窝，如实显示）。
     */
    public static String boundIp() {
        String fallback = null;
        for (Addr a : ipv4All()) {
            if (isPseudo(a.iface)) continue;
            if (isShareable(a.iface)) return a.ip;
            if (fallback == null) fallback = a.ip;
        }
        return fallback;
    }

    private static boolean isCellular(String iface) {
        return iface.startsWith("rmnet") || iface.startsWith("ccmni") || iface.startsWith("pdp");
    }

    /** 隧道/点对点等虚拟网卡：地址对局域网没用。 */
    private static boolean isPseudo(String iface) {
        return iface.startsWith("tun") || iface.startsWith("ppp") || iface.startsWith("dummy");
    }

    /** 真实可共享的网卡：WiFi、热点（ap0/softap0/swlan0）、网线、USB 共享。 */
    private static boolean isShareable(String iface) {
        return iface.startsWith("wlan") || iface.startsWith("swlan") || iface.startsWith("ap")
                || iface.startsWith("softap") || iface.startsWith("eth") || iface.startsWith("rndis");
    }

    /** 一个 IPv4 地址及其网卡名。 */
    public static final class Addr {
        public final String iface;
        public final String ip;
        Addr(String iface, String ip) {
            this.iface = iface;
            this.ip = ip;
        }
        public boolean cellular() {
            return isCellular(iface);
        }
    }

    /** 所有非回环 IPv4 地址（含蜂窝），按系统枚举顺序。用于把「当前网络」如实显示出来。 */
    public static List<Addr> ipv4All() {
        List<Addr> out = new ArrayList<>();
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress a : Collections.list(nif.getInetAddresses())) {
                    if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) {
                        out.add(new Addr(nif.getName(), a.getHostAddress()));
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** "wlan0 192.168.1.7" / "rmnet_data0 10.1.2.3（蜂窝）"，没有地址时返回空串。 */
    public static String ifaceSummary() {
        StringBuilder sb = new StringBuilder();
        for (Addr a : ipv4All()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(a.iface).append(' ').append(a.ip);
            if (a.cellular()) sb.append("（蜂窝）");
        }
        return sb.toString();
    }

    /** 当前生效的接入方式：WiFi / 移动数据 / 以太网 / VPN，判断不了就给「未知网络」。 */
    public static String networkLabel(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "未知网络";
            android.net.Network net = cm.getActiveNetwork();
            if (net == null) return "无网络";
            NetworkCapabilities c = cm.getNetworkCapabilities(net);
            if (c == null) return "未知网络";
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "WiFi";
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "移动数据";
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return "以太网";
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return "VPN";
        } catch (Exception ignored) {
        }
        return "未知网络";
    }
}
