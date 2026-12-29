package com.limelight.streamhub;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Shared by capability negotiation and the decoder request; never changes dimensions. */
public final class HubTransportPolicy {
    static final String BITRATE_KBPS = "seekbar_bitrate_kbps";
    static final String LEGACY_BITRATE = "seekbar_bitrate";
    static final String LEGACY_CUSTOM_BITRATE = "edit_diy_bitrate";

    private HubTransportPolicy() { }

    // The wireless display picker sends "lan" and supplies the account fallback. USB never does.
    static boolean canStartRemote(String link, boolean foreground, boolean usesAccount, boolean hasFallback) {
        return foreground && usesAccount && hasFallback && ("auto".equals(link) || "lan".equals(link));
    }

    /** A hint for ordering only. Never add a destination or skip the pinned /info check. */
    static final class VerifiedDirect {
        final String host, route, binding, transport, network;
        final long at;

        VerifiedDirect(String host, String route, String binding, String transport, String network, long at) {
            this.host = host;
            this.route = route;
            this.binding = binding;
            this.transport = transport;
            this.network = network;
            this.at = at;
        }

        String preferred(List<String> eligible, String binding, String transport, String network,
                long now, Function<String, String> type) {
            if (binding.isEmpty() || !this.binding.equals(binding) || !this.transport.equals(transport)
                    || network.isEmpty() || "unknown".equals(network) || !this.network.equals(network)
                    || now < at || now - at >= TimeUnit.MINUTES.toMillis(2)
                    || !("usb".equals(route) || "lan".equals(route))
                    || !eligible.contains(host) || !route.equals(type.apply(host))) return "";
            return host;
        }
    }

    public static boolean manualBitrate(android.content.SharedPreferences prefs, boolean metered, String preset) {
        // PreferenceConfiguration writes zero even when the metered rate is automatic.
        if (metered) return prefs.getInt("seekbar_metered_bitrate_kbps", 0) > 0;
        return "advanced".equals(preset) && hasManualBitrate(prefs);
    }

    static boolean hasManualBitrate(android.content.SharedPreferences prefs) {
        // A profile's explicit zero masks inherited manual values, including both legacy keys.
        if (prefs.contains(BITRATE_KBPS)) return prefs.getInt(BITRATE_KBPS, 0) > 0;
        return prefs.contains(LEGACY_BITRATE) || prefs.contains(LEGACY_CUSTOM_BITRATE);
    }

    static int wirelessTabletFps(HubStore store) {
        return "90".equals(store.get("tabletWirelessFps", "60")) ? 90 : 60;
    }
    public static boolean wireless(String route) {
        return "lan".equals(route) || "remote".equals(route);
    }
    static int tabletFpsLimit(HubStore store, String route) {
        if ("usb".equals(route)) return 90;
        return wireless(route) ? wirelessTabletFps(store) : 60;
    }
    public static float limitFps(float requested, String route, HubStore store) {
        return Math.min(requested, tabletFpsLimit(store, route));
    }
    public static int bitrateCap(String quality, String route, boolean metered) {
        boolean clear = "clear".equals(quality);
        int cap = "usb".equals(route) ? (clear ? 24000 : 12000) :
                "remote".equals(route) ? (clear ? 10000 : 6000) : (clear ? 16000 : 8000);
        return metered ? Math.min(cap, 6000) : cap;
    }
}
