package com.limelight.streamhub;

import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Select the actual destination route; USB mode cannot silently stream over Wi-Fi. */
public final class HubRoutes {
    private HubRoutes() { }
    public static boolean isIpv4(String host) {
        if (host == null || !host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return false;
        for (String part : host.split("\\.")) if (Integer.parseInt(part) > 255) return false;
        return true;
    }
    public static boolean isUsableIpv4(String host) {
        if (!isIpv4(host)) return false;
        String[] parts = host.split("\\.");
        for (String part : parts) if (part.length() > 1 && part.startsWith("0")) return false;
        int a = Integer.parseInt(parts[0]), b = Integer.parseInt(parts[1]);
        return a > 0 && a < 224 && a != 127 && !(a == 169 && b == 254);
    }
    private static boolean inSubnet(byte[] own, byte[] target, int prefix) {
        if (own.length != target.length || prefix <= 0) return false;
        for (int i = 0; i < own.length && prefix > 0; i++, prefix -= 8) {
            int mask = prefix >= 8 ? 255 : 255 << (8 - prefix);
            if ((own[i] & mask) != (target[i] & mask)) return false;
        }
        return true;
    }
    // A selection or merge sees one interface list. A later operation must see a network change.
    private List<NetworkInterface> interfaces;
    private List<InterfaceAddress> usb;
    private boolean scanned;

    static HubRoutes snapshot() { return new HubRoutes(); }

    List<NetworkInterface> interfaces() {
        if (!scanned) {
            scanned = true;
            try {
                Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
                if (all != null) interfaces = Collections.list(all);
            } catch (SocketException | SecurityException ignored) { }
        }
        return interfaces;
    }

    private List<InterfaceAddress> usbAddresses() {
        if (usb == null) {
            usb = new ArrayList<>();
            if (interfaces() == null) return usb;
            try {
                for (NetworkInterface nic : interfaces) {
                    String name = nic.getName().toLowerCase(Locale.ROOT);
                    if (name.contains("rndis") || name.contains("usb") || name.contains("ncm"))
                        usb.addAll(nic.getInterfaceAddresses());
                }
            } catch (SecurityException ignored) { usb.clear(); }
        }
        return usb;
    }

    /** Both sides are validated IPv4 literals; only the same attached subnet can replace an address. */
    boolean replacedUsb(String saved, Set<String> fresh) {
        if (usbAddresses().isEmpty()) return false;
        try {
            byte[] target = InetAddress.getByName(saved).getAddress();
            for (InterfaceAddress address : usb) {
                byte[] own = address.getAddress().getAddress();
                int prefix = address.getNetworkPrefixLength();
                if (!inSubnet(own, target, prefix)) continue;
                for (String host : fresh)
                    if (inSubnet(own, InetAddress.getByName(host).getAddress(), prefix)) return true;
            }
        } catch (UnknownHostException | SecurityException ignored) { }
        return false;
    }

    static boolean isRemote(String host) {
        return host.startsWith("100.") || host.toLowerCase(Locale.ROOT).startsWith("fd7a:") || host.endsWith(".ts.net");
    }

    String classify(String host) {
        if (isRemote(host)) return "remote";
        if (usbAddresses().isEmpty()) return "lan";
        try {
            byte[] target = InetAddress.getByName(host).getAddress();
            for (InterfaceAddress address : usb)
                if (inSubnet(address.getAddress().getAddress(), target, address.getNetworkPrefixLength())) return "usb";
        } catch (UnknownHostException | SecurityException ignored) { }
        return "lan";
    }

    int priority(String host) {
        String type = classify(host);
        return "usb".equals(type) ? 0 : "lan".equals(type) ? 1 : 2;
    }

    public static String type(String host) { return snapshot().classify(host); }
    public static List<String> candidates(String saved, String selection) {
        HubRoutes routes = snapshot();
        List<String> hosts = new ArrayList<>();
        for (String part : saved.split("[,;，；\\s]+")) {
            String host = part.trim();
            if (isUsableIpv4(host) && !hosts.contains(host) && ("auto".equals(selection) || selection.equals(routes.classify(host)))) hosts.add(host);
        }
        if ("auto".equals(selection)) hosts.sort(Comparator.comparingInt(routes::priority));
        return hosts;
    }
    public static List<String> usableAddresses(String saved) {
        List<String> hosts = new ArrayList<>();
        for (String part : saved.split("[,;，；\\s]+")) {
            String host = part.trim();
            if (isUsableIpv4(host) && !hosts.contains(host)) hosts.add(host);
        }
        return hosts;
    }
    public static String label(String host) { String type = type(host); return "usb".equals(type) ? "局域网/USB" : "remote".equals(type) ? "异地网络" : "局域网/USB"; }
}
