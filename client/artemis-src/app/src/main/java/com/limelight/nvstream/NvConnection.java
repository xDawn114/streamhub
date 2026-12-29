package com.limelight.nvstream;

import static java.lang.Thread.sleep;

import android.app.ActivityManager;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.RouteInfo;
import android.os.Build;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Objects;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.Semaphore;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

import org.xmlpull.v1.XmlPullParserException;

import com.limelight.LimeLog;
import com.limelight.nvstream.av.audio.AudioRenderer;
import com.limelight.nvstream.av.video.VideoDecoderRenderer;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.http.HostHttpResponseException;
import com.limelight.nvstream.http.LimelightCryptoProvider;
import com.limelight.nvstream.http.NvApp;
import com.limelight.nvstream.http.NvHTTP;
import com.limelight.nvstream.http.PairingManager;
import com.limelight.nvstream.input.MouseButtonPacket;
import com.limelight.nvstream.jni.MoonBridge;

public class NvConnection {
    private final com.limelight.streamhub.HubInputGate inputGate = new com.limelight.streamhub.HubInputGate();
    public void setInputEnabled(boolean enabled) { inputGate.setEnabled(enabled); }
    public boolean isInputEnabled() { return inputGate.enabled(); }

    // Context parameters
    private LimelightCryptoProvider cryptoProvider;
    private String uniqueId;
    private ConnectionContext context;
    private static final Semaphore connectionAllowed = new Semaphore(1);
    private final Object lifecycleLock = new Object();
    private volatile boolean stopped;
    private Thread startupThread;
    // Changes require both MoonBridge.class and lifecycleLock, in that order.
    private boolean ownsBridge;
    private final boolean isMonkey;
    private final Context appContext;
    /** Optional numeric startup observer; unused by upstream/unmanaged sessions. */
    public interface StartupTimeline {
        void stageStarted(String key);
        void stageCompleted(String key);
    }
    private volatile StartupTimeline startupTimeline;
    public void setStartupTimeline(StartupTimeline listener) { startupTimeline = listener; }
    private void startupBegin(String key) {
        StartupTimeline listener = startupTimeline;
        if (listener != null) listener.stageStarted(key);
    }
    private void startupEnd(String key) {
        StartupTimeline listener = startupTimeline;
        if (listener != null) listener.stageCompleted(key);
    }

    public NvConnection(Context appContext, ComputerDetails.AddressTuple host, int httpsPort, String uniqueId, StreamConfiguration config, LimelightCryptoProvider cryptoProvider, X509Certificate serverCert)
    {
        this.appContext = appContext;
        this.cryptoProvider = cryptoProvider;
        this.uniqueId = uniqueId;

        this.context = new ConnectionContext();
        this.context.serverAddress = host;
        this.context.httpsPort = httpsPort;
        this.context.streamConfig = config;
        this.context.serverCert = serverCert;

        // This is unique per connection
        this.context.riKey = generateRiAesKey();
        this.context.riKeyId = generateRiKeyId();

        this.isMonkey = ActivityManager.isUserAMonkey();
    }

    private static SecretKey generateRiAesKey() {
        try {
            KeyGenerator keyGen = KeyGenerator.getInstance("AES");

            // RI keys are 128 bits
            keyGen.init(128);

            return keyGen.generateKey();
        } catch (NoSuchAlgorithmException e) {
            e.printStackTrace();
            throw new RuntimeException(e);
        }
    }

    private static int generateRiKeyId() {
        return new SecureRandom().nextInt();
    }

    public void stop() {
        synchronized (lifecycleLock) {
            if (!stopped) {
                stopped = true;
                if (ownsBridge) {
                    // Native start holds MoonBridge.class. Interrupt before waiting for it,
                    // while this instance still owns the global bridge.
                    MoonBridge.interruptConnection();
                } else if (startupThread != null) {
                    startupThread.interrupt();
                }
            }
            if (!ownsBridge) return;
        }

        synchronized (MoonBridge.class) {
            // Failed startup or a concurrent stop may have already released our bridge.
            if (!ownsBridge) return;
            try {
                MoonBridge.stopConnection();
            } finally {
                releaseBridge();
            }
        }
    }

    private void releaseBridge() {
        try {
            MoonBridge.cleanupBridge();
        } finally {
            synchronized (lifecycleLock) {
                ownsBridge = false;
                connectionAllowed.release();
            }
        }
    }

    private InetAddress resolveServerAddress() throws IOException {
        // Try to find an address that works for this host
        InetAddress[] addrs = InetAddress.getAllByName(context.serverAddress.address);
        for (InetAddress addr : addrs) {
            try (Socket s = new Socket()) {
                s.setSoLinger(true, 0);
                s.connect(new InetSocketAddress(addr, context.serverAddress.port), 1000);
                return addr;
            } catch (IOException e) {
                e.printStackTrace();
            }
        }

        // If we made it here, we didn't manage to find a working address. If DNS returned any
        // address, we'll use the first available address and hope for the best.
        if (addrs.length > 0) {
            return addrs[0];
        }
        else {
            throw new IOException("No addresses found for "+context.serverAddress);
        }
    }

    private int detectServerConnectionType() {
        ConnectivityManager connMgr = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Network activeNetwork = connMgr.getActiveNetwork();
            if (activeNetwork != null) {
                NetworkCapabilities netCaps = connMgr.getNetworkCapabilities(activeNetwork);
                if (netCaps != null) {
                    if (netCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                            !netCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                        // VPNs are treated as remote connections
                        return StreamConfiguration.STREAM_CFG_REMOTE;
                    }
                    else if (netCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        // Cellular is always treated as remote to avoid any possible
                        // issues with 464XLAT or similar technologies.
                        return StreamConfiguration.STREAM_CFG_REMOTE;
                    }
                }

                // Check if the server address is on-link
                LinkProperties linkProperties = connMgr.getLinkProperties(activeNetwork);
                if (linkProperties != null) {
                    InetAddress serverAddress;
                    try {
                        serverAddress = resolveServerAddress();
                    } catch (IOException e) {
                        e.printStackTrace();

                        // We can't decide without being able to resolve the server address
                        return StreamConfiguration.STREAM_CFG_AUTO;
                    }

                    // If the address is in the NAT64 prefix, always treat it as remote
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        IpPrefix nat64Prefix = linkProperties.getNat64Prefix();
                        if (nat64Prefix != null && nat64Prefix.contains(serverAddress)) {
                            return StreamConfiguration.STREAM_CFG_REMOTE;
                        }
                    }

                    for (RouteInfo route : linkProperties.getRoutes()) {
                        // Skip non-unicast routes (which are all we get prior to Android 13)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && route.getType() != RouteInfo.RTN_UNICAST) {
                            continue;
                        }

                        // Find the first route that matches this address
                        if (route.matches(serverAddress)) {
                            // If there's no gateway, this is an on-link destination
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                // We want to use hasGateway() because getGateway() doesn't adhere
                                // to documented behavior of returning null for on-link addresses.
                                if (!route.hasGateway()) {
                                    return StreamConfiguration.STREAM_CFG_LOCAL;
                                }
                            }
                            else {
                                // getGateway() is documented to return null for on-link destinations,
                                // but it actually returns the unspecified address (0.0.0.0 or ::).
                                InetAddress gateway = route.getGateway();
                                if (gateway == null || gateway.isAnyLocalAddress()) {
                                    return StreamConfiguration.STREAM_CFG_LOCAL;
                                }
                            }

                            // We _should_ stop after the first matching route, but for some reason
                            // Android doesn't always report IPv6 routes in descending order of
                            // specificity and metric. To handle that case, we enumerate all matching
                            // routes, assuming that an on-link route will always be preferred.
                        }
                    }
                }
            }
        }
        else {
            NetworkInfo activeNetworkInfo = connMgr.getActiveNetworkInfo();
            if (activeNetworkInfo != null) {
                switch (activeNetworkInfo.getType()) {
                    case ConnectivityManager.TYPE_VPN:
                    case ConnectivityManager.TYPE_MOBILE:
                    case ConnectivityManager.TYPE_MOBILE_DUN:
                    case ConnectivityManager.TYPE_MOBILE_HIPRI:
                    case ConnectivityManager.TYPE_MOBILE_MMS:
                    case ConnectivityManager.TYPE_MOBILE_SUPL:
                    case ConnectivityManager.TYPE_WIMAX:
                        // VPNs and cellular connections are always remote connections
                        return StreamConfiguration.STREAM_CFG_REMOTE;
                }
            }
        }

        // If we can't determine the connection type, let moonlight-common-c decide.
        return StreamConfiguration.STREAM_CFG_AUTO;
    }

    private boolean startApp() throws XmlPullParserException, IOException
    {
        NvHTTP h = new NvHTTP(context.serverAddress, context.httpsPort, uniqueId, context.serverCert, cryptoProvider);
        if (startupTimeline != null) h.enableStartupTiming();

        String serverInfo;
        startupBegin("app-serverinfo");
        try {
            if (stopped) return false;
            serverInfo = h.getServerInfo(true);
        }
        finally { startupEnd("app-serverinfo"); }
        if (stopped) return false;

        context.serverAppVersion = h.getServerVersion(serverInfo);
        if (context.serverAppVersion == null) {
            context.connListener.displayMessage("Server version malformed");
            return false;
        }

        ComputerDetails details = h.getComputerDetails(serverInfo);
        context.isNvidiaServerSoftware = details.nvidiaServer;

        // May be missing for older servers
        context.serverGfeVersion = h.getGfeVersion(serverInfo);

        if (details.pairState != PairingManager.PairState.PAIRED) {
            context.connListener.displayMessage("Device not paired with computer");
            return false;
        }

        context.serverCodecModeSupport = (int)h.getServerCodecModeSupport(serverInfo);

        context.negotiatedHdr = (context.streamConfig.getSupportedVideoFormats() & MoonBridge.VIDEO_FORMAT_MASK_10BIT) != 0;
        if ((context.serverCodecModeSupport & 0x20200) == 0 && context.negotiatedHdr) {
            context.connListener.displayTransientMessage("Your PC GPU does not support streaming HDR. The stream will be SDR.");
            context.negotiatedHdr = false;
        }

        //
        // Decide on negotiated stream parameters now
        //

        // Check for a supported stream resolution
        if ((context.streamConfig.getWidth() > 4096 || context.streamConfig.getHeight() > 4096) &&
                (context.serverCodecModeSupport & 0x200) == 0 && context.isNvidiaServerSoftware) {
            context.connListener.displayMessage("Your host PC does not support streaming at resolutions above 4K.");
            return false;
        }
        else if ((context.streamConfig.getWidth() > 4096 || context.streamConfig.getHeight() > 4096) &&
                (context.streamConfig.getSupportedVideoFormats() & ~MoonBridge.VIDEO_FORMAT_MASK_H264) == 0) {
            context.connListener.displayMessage("Your streaming device must support HEVC or AV1 to stream at resolutions above 4K.");
            return false;
        }
        else if (context.streamConfig.getHeight() >= 2160 && !h.supports4K(serverInfo)) {
            // Client wants 4K but the server can't do it
            context.connListener.displayTransientMessage("You must update GeForce Experience to stream in 4K. The stream will be 1080p.");

            // Lower resolution to 1080p
            context.negotiatedWidth = 1920;
            context.negotiatedHeight = 1080;
        }
        else {
            // Take what the client wanted
            context.negotiatedWidth = context.streamConfig.getWidth();
            context.negotiatedHeight = context.streamConfig.getHeight();
        }

        // We will perform some connection type detection if the caller asked for it
        startupBegin("connection-type");
        try {
            if (context.streamConfig.getRemote() == StreamConfiguration.STREAM_CFG_AUTO) {
                context.negotiatedRemoteStreaming = detectServerConnectionType();
                context.negotiatedPacketSize =
                        context.negotiatedRemoteStreaming == StreamConfiguration.STREAM_CFG_REMOTE ?
                                1024 : context.streamConfig.getMaxPacketSize();
            }
            else {
                context.negotiatedRemoteStreaming = context.streamConfig.getRemote();
                context.negotiatedPacketSize = context.streamConfig.getMaxPacketSize();
            }
        } finally { startupEnd("connection-type"); }

        //
        // Video stream format will be decided during the RTSP handshake
        //

        NvApp app = context.streamConfig.getApp();
        if (stopped) return false;

        // If the client did not provide an exact app ID, do a lookup with the applist
        if (!context.streamConfig.getApp().isInitialized()) {
            LimeLog.info("Using deprecated app lookup method - Please specify an app ID in your StreamConfiguration instead");
            app = h.getAppByName(context.streamConfig.getApp().getAppName());
            if (stopped) return false;
            if (app == null) {
                context.connListener.displayMessage("The app " + context.streamConfig.getApp().getAppName() + " is not in GFE app list");
                return false;
            }
        }

        // If there's a game running, resume it
        if (details.runningGameId != 0 || (details.runningGameUUID != null && !details.runningGameUUID.isEmpty())) {
            try {
                if (details.runningGameId == app.getAppId() || Objects.equals(details.runningGameUUID, app.getAppUUID())) {
                    if (!launchAppTimed(h, "resume", app, context.negotiatedHdr)) {
                        if (stopped) return false;
                        context.connListener.displayMessage("Failed to resume existing session");
                        return false;
                    }
                } else if (Objects.equals(NvApp.REMOTE_INPUT_UUID, app.getAppUUID())) {
                    // When launching InputOnly, we shouldn't try terminating the current running app
                    return launchNotRunningApp(h, context);
                } else {
                    return quitAndLaunch(h, context);
                }
            } catch (HostHttpResponseException e) {
                if (stopped) return false;
                if (e.getErrorCode() == 470) {
                    // This is the error you get when you try to resume a session that's not yours.
                    // Because this is fairly common, we'll display a more detailed message.
                    context.connListener.displayMessage("This session wasn't started by this device," +
                            " so it cannot be resumed. End streaming on the original " +
                            "device or the PC itself and try again. (Error code: "+e.getErrorCode()+")");
                    return false;
                }
                else if (e.getErrorCode() == 525) {
                    context.connListener.displayMessage("The application is minimized. Resume it on the PC manually or " +
                            "quit the session and start streaming again.");
                    return false;
                } else {
                    throw e;
                }
            }

            LimeLog.info("Resumed existing game session");
            return true;
        }
        else {
            return launchNotRunningApp(h, context);
        }
    }

    protected boolean quitAndLaunch(NvHTTP h, ConnectionContext context) throws IOException,
            XmlPullParserException {
        if (stopped) return false;
        try {
            if (!h.quitApp()) {
                if (stopped) return false;
                context.connListener.displayMessage("Failed to quit previous session! You must quit it manually");
                return false;
            }
        } catch (HostHttpResponseException e) {
            if (stopped) return false;
            if (e.getErrorCode() == 599) {
                context.connListener.displayMessage("This session wasn't started by this device," +
                        " so it cannot be quit. End streaming on the original " +
                        "device or the PC itself. (Error code: "+e.getErrorCode()+")");
                return false;
            }
            else {
                throw e;
            }
        }

        return launchNotRunningApp(h, context);
    }

    private boolean launchNotRunningApp(NvHTTP h, ConnectionContext context)
            throws IOException, XmlPullParserException {
        // Launch the app since it's not running
        if (!launchAppTimed(h, "launch", context.streamConfig.getApp(), context.negotiatedHdr)) {
            if (stopped) return false;
            context.connListener.displayMessage("Failed to launch application");
            return false;
        }

        LimeLog.info("Launched new game session");

        return true;
    }

    private boolean launchAppTimed(NvHTTP http, String action, NvApp app, boolean hdr)
            throws IOException, XmlPullParserException {
        String key = "resume".equals(action) ? "app-resume" : "app-launch";
        startupBegin(key);
        try { return !stopped && http.launchApp(context, action, app.getAppUUID(), app.getAppId(), hdr); }
        finally { startupEnd(key); }
    }

    public void start(final AudioRenderer audioRenderer, final VideoDecoderRenderer videoDecoderRenderer, final NvConnectionListener connectionListener)
    {
        Thread worker = new Thread(() -> {
            String appName = context.streamConfig.getApp().getAppName();
            try {
                if (stopped) return;
                context.connListener = connectionListener;
                context.videoCapabilities = videoDecoderRenderer.getCapabilities();
                if (stopped) return;
                context.connListener.stageStarting(appName);

                int tryCount = 0;

                do {
                    if (stopped) return;
                    boolean retry = false;
                    try {
                        boolean appStarted;
                        startupBegin("host-app-start");
                        try { appStarted = !stopped && startApp(); }
                        finally { startupEnd("host-app-start"); }
                        if (stopped) return;
                        if (!appStarted) {
                            retry = context.connListener.stageFailed(appName, 0, 0);
                            if (!retry || stopped) {
                                return;
                            }
                        }
                        context.connListener.stageComplete(appName);
                    } catch (HostHttpResponseException e) {
                        if (stopped) return;
                        LimeLog.warning("Media startup rejected, status=" + e.getErrorCode());
                        context.connListener.displayMessage(e.getMessage());
                        retry = context.connListener.stageFailed(appName, 0, e.getErrorCode());
                        if (!retry) {
                            return;
                        }
                    } catch (XmlPullParserException | IOException e) {
                        if (stopped) return;
                        LimeLog.warning("Media startup failed, type=" + e.getClass().getSimpleName());
                        context.connListener.displayMessage(e.getMessage());
                        retry = context.connListener.stageFailed(appName, MoonBridge.ML_PORT_FLAG_TCP_47984 | MoonBridge.ML_PORT_FLAG_TCP_47989, tryCount < 2 ? 0 : -408);
                        if (!retry) {
                            return;
                        }
                    }

                    if (stopped) return;
                    if (!retry) break;
                    tryCount += 1;

                    try {
                        startupBegin("app-retry-backoff");
                        if (!stopped) sleep(2000);
                    } finally { startupEnd("app-retry-backoff"); }
                } while (tryCount < 5);

                if (stopped) return;
                if (tryCount >= 5) {
                    context.connListener.stageFailed(appName, 0, -408);
                    return;
                }

                startNative(audioRenderer, videoDecoderRenderer, connectionListener);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (!stopped) {
                    connectionListener.displayMessage(e.getMessage());
                    connectionListener.stageFailed(appName, 0, 0);
                }
            } finally {
                synchronized (lifecycleLock) {
                    startupThread = null;
                }
            }
        });
        synchronized (lifecycleLock) {
            if (stopped || startupThread != null || ownsBridge) return;
            startupThread = worker;
            worker.start();
        }
    }

    private void startNative(AudioRenderer audioRenderer, VideoDecoderRenderer videoDecoderRenderer,
                             NvConnectionListener connectionListener) throws InterruptedException {
        ByteBuffer ib = ByteBuffer.allocate(16);
        ib.putInt(context.riKeyId);

        boolean pendingPermit = false;
        try {
            startupBegin("connection-semaphore");
            try {
                if (stopped) return;
                connectionAllowed.acquire();
                pendingPermit = true;
            } finally { startupEnd("connection-semaphore"); }
            if (stopped) return;

            startupBegin("native-lock-wait");
            synchronized (MoonBridge.class) {
                startupEnd("native-lock-wait");
                if (stopped) return;
                startupBegin("native-start");
                boolean started = false;
                try {
                    synchronized (lifecycleLock) {
                        if (stopped) return;
                        // Only the bridge owner may interrupt native startup or release its permit.
                        ownsBridge = true;
                        pendingPermit = false;
                        MoonBridge.setupBridge(videoDecoderRenderer, audioRenderer, connectionListener);
                    }
                    if (stopped) return;
                    started = MoonBridge.startConnection(context.serverAddress.address,
                            context.serverAppVersion, context.serverGfeVersion, context.rtspSessionUrl,
                            context.serverCodecModeSupport,
                            context.negotiatedWidth, context.negotiatedHeight,
                            context.streamConfig.getRefreshRate(), context.streamConfig.getBitrate(),
                            context.negotiatedPacketSize, context.negotiatedRemoteStreaming,
                            context.streamConfig.getAudioConfiguration().toInt(),
                            context.streamConfig.getSupportedVideoFormats(),
                            context.streamConfig.getClientRefreshRateX100(),
                            context.riKey.getEncoded(), ib.array(),
                            context.videoCapabilities,
                            context.streamConfig.getColorSpace(),
                            context.streamConfig.getColorRange(), context.streamConfig.isAdaptiveBitrateEnabled()) == 0;
                } finally {
                    // LiStartConnection unwinds native state on failure without a caller stop.
                    if (!started && ownsBridge) releaseBridge();
                    startupEnd("native-start");
                }
            }
        } finally {
            if (pendingPermit) connectionAllowed.release();
        }
    }

    public void sendExecServerCmd(final int cmdId) {
        if (!isMonkey) {
            inputGate.run(() -> MoonBridge.sendExecServerCmd(cmdId));
        }
    }

    public void sendMouseMove(final short deltaX, final short deltaY)
    {
        if (!isMonkey) {
            inputGate.run(() -> MoonBridge.sendMouseMove(deltaX, deltaY));
        }
    }

    public void sendMousePosition(short x, short y, short referenceWidth, short referenceHeight)
    {
        if (!isMonkey) {
            inputGate.run(() -> MoonBridge.sendMousePosition(x, y, referenceWidth, referenceHeight));
        }
    }

    public void sendMouseMoveAsMousePosition(short deltaX, short deltaY, short referenceWidth, short referenceHeight)
    {
        if (!isMonkey) {
            inputGate.run(() -> MoonBridge.sendMouseMoveAsMousePosition(deltaX, deltaY, referenceWidth, referenceHeight));
        }
    }

    public void sendMouseButtonDown(final byte mouseButton)
    {
        if (!isMonkey) {
            inputGate.press("mouse:" + mouseButton,
                    () -> MoonBridge.sendMouseButton(MouseButtonPacket.PRESS_EVENT, mouseButton),
                    () -> MoonBridge.sendMouseButton(MouseButtonPacket.RELEASE_EVENT, mouseButton));
        }
    }

    public void sendMouseButtonUp(final byte mouseButton)
    {
        if (!isMonkey) {
            inputGate.release("mouse:" + mouseButton,
                    () -> MoonBridge.sendMouseButton(MouseButtonPacket.RELEASE_EVENT, mouseButton));
        }
    }

    public void sendControllerInput(final short controllerNumber,
            final short activeGamepadMask, final int buttonFlags,
            final byte leftTrigger, final byte rightTrigger,
            final short leftStickX, final short leftStickY,
            final short rightStickX, final short rightStickY)
    {
        if (!isMonkey) {
            inputGate.press("controller:" + controllerNumber,
                    () -> MoonBridge.sendMultiControllerInput(controllerNumber, activeGamepadMask, buttonFlags,
                            leftTrigger, rightTrigger, leftStickX, leftStickY, rightStickX, rightStickY),
                    () -> MoonBridge.sendMultiControllerInput(controllerNumber, activeGamepadMask, 0,
                            (byte) 0, (byte) 0, (short) 0, (short) 0, (short) 0, (short) 0));
        }
    }

    public void sendKeyboardInput(final short keyMap, final byte keyDirection, final byte modifier, final byte flags) {
        if (!isMonkey) {
            if (keyDirection == com.limelight.nvstream.input.KeyboardPacket.KEY_DOWN)
                inputGate.press("key:" + keyMap, () -> MoonBridge.sendKeyboardInput(keyMap, keyDirection, modifier, flags),
                        () -> MoonBridge.sendKeyboardInput(keyMap, com.limelight.nvstream.input.KeyboardPacket.KEY_UP, (byte) 0, flags));
            else inputGate.release("key:" + keyMap, () -> MoonBridge.sendKeyboardInput(keyMap, keyDirection, modifier, flags));
        }
    }

    public void sendMouseScroll(final byte scrollClicks) {
        if (!isMonkey) {
            inputGate.run(() -> MoonBridge.sendMouseHighResScroll((short)(scrollClicks * 120))); // WHEEL_DELTA
        }
    }

    public void sendMouseHScroll(final byte scrollClicks) {
        if (!isMonkey) {
            inputGate.run(() -> MoonBridge.sendMouseHighResHScroll((short)(scrollClicks * 120))); // WHEEL_DELTA
        }
    }

    public void sendMouseHighResScroll(final short scrollAmount) {
        if (!isMonkey) {
            inputGate.run(() -> MoonBridge.sendMouseHighResScroll(scrollAmount));
        }
    }

    public void sendMouseHighResHScroll(final short scrollAmount) {
        if (!isMonkey) {
            inputGate.run(() -> MoonBridge.sendMouseHighResHScroll(scrollAmount));
        }
    }

    public int sendTouchEvent(byte eventType, int pointerId, float x, float y, float pressureOrDistance,
                              float contactAreaMajor, float contactAreaMinor, short rotation) {
        if (!isMonkey) {
            return inputGate.contact("touch:" + pointerId,
                    eventType == MoonBridge.LI_TOUCH_EVENT_UP || eventType == MoonBridge.LI_TOUCH_EVENT_CANCEL || eventType == MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL,
                    () -> MoonBridge.sendTouchEvent(eventType, pointerId, x, y, pressureOrDistance, contactAreaMajor, contactAreaMinor, rotation),
                    () -> MoonBridge.sendTouchEvent(MoonBridge.LI_TOUCH_EVENT_CANCEL, pointerId, x, y, 0, 0, 0, rotation));
        }
        else {
            return MoonBridge.LI_ERR_UNSUPPORTED;
        }
    }

    public int sendPenEvent(byte eventType, byte toolType, byte penButtons, float x, float y,
                            float pressureOrDistance, float contactAreaMajor, float contactAreaMinor,
                            short rotation, byte tilt) {
        if (!isMonkey) {
            return inputGate.contact("pen", eventType == MoonBridge.LI_TOUCH_EVENT_UP || eventType == MoonBridge.LI_TOUCH_EVENT_CANCEL,
                    () -> MoonBridge.sendPenEvent(eventType, toolType, penButtons, x, y, pressureOrDistance, contactAreaMajor, contactAreaMinor, rotation, tilt),
                    () -> MoonBridge.sendPenEvent(MoonBridge.LI_TOUCH_EVENT_CANCEL, toolType, (byte) 0, x, y, 0, 0, 0, rotation, tilt));
        }
        else {
            return MoonBridge.LI_ERR_UNSUPPORTED;
        }
    }

    public int sendControllerArrivalEvent(byte controllerNumber, short activeGamepadMask, byte type,
                                          int supportedButtonFlags, short capabilities) {
        return inputGate.call(() -> MoonBridge.sendControllerArrivalEvent(controllerNumber, activeGamepadMask, type, supportedButtonFlags, capabilities));
    }

    public int sendControllerTouchEvent(byte controllerNumber, byte eventType, int pointerId,
                                        float x, float y, float pressure) {
        if (!isMonkey) {
            return inputGate.contact("pad:" + controllerNumber + ":" + pointerId,
                    eventType == MoonBridge.LI_TOUCH_EVENT_UP || eventType == MoonBridge.LI_TOUCH_EVENT_CANCEL,
                    () -> MoonBridge.sendControllerTouchEvent(controllerNumber, eventType, pointerId, x, y, pressure),
                    () -> MoonBridge.sendControllerTouchEvent(controllerNumber, MoonBridge.LI_TOUCH_EVENT_CANCEL, pointerId, x, y, 0));
        }
        else {
            return MoonBridge.LI_ERR_UNSUPPORTED;
        }
    }

    public int sendControllerMotionEvent(byte controllerNumber, byte motionType,
                                         float x, float y, float z) {
        if (!isMonkey) {
            return inputGate.call(() -> MoonBridge.sendControllerMotionEvent(controllerNumber, motionType, x, y, z));
        }
        else {
            return MoonBridge.LI_ERR_UNSUPPORTED;
        }
    }

    public void sendControllerBatteryEvent(byte controllerNumber, byte batteryState, byte batteryPercentage) {
        inputGate.run(() -> MoonBridge.sendControllerBatteryEvent(controllerNumber, batteryState, batteryPercentage));
    }

    public void sendUtf8Text(final String text) {
        if (!isMonkey) {
            inputGate.run(() -> MoonBridge.sendUtf8Text(text));
        }
    }

    public static String findExternalAddressForMdns(String stunHostname, int stunPort) {
        return MoonBridge.findExternalAddressIP4(stunHostname, stunPort);
    }
}
