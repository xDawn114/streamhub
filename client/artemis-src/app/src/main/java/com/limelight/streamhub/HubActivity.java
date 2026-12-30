package com.limelight.streamhub;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.RadioGroup;
import android.widget.RadioButton;
import android.graphics.drawable.RippleDrawable;
import android.widget.TextView;
import android.os.Build;
import android.content.res.Configuration;
import org.json.JSONObject;
import com.limelight.Game;
import com.limelight.R;
import com.limelight.streamhub.networking.EmbeddedNetwork;
import com.limelight.streamhub.networking.EmbeddedVpnService;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.Collections;

/** Saved PCs keep independent trust; one active PC owns the current controls. */
public final class HubActivity extends Activity {
    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        HubAurora.noteInteraction(this);
    }

    private static final int REQUEST_AUTO_VPN = 83;
    private static final int REQUEST_LOGIN_VPN = 84;
    private int ACCENT, ACCENT_DARK, TEXT, MUTED, BACKGROUND, SURFACE, BORDER, FIELD;
    private int SELECTED, SUCCESS, WARNING, DANGER, ON_ACCENT, RIPPLE;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final HubPresenceProbe presenceProbe = new HubPresenceProbe();
    private HubStore store;
    private HubUpdates updates;
    private final Runnable checkAppUpdates =
            () -> {
                if (this.foreground && !this.busy && updates != null) updates.maybeCheck();
            };
    private TextView status, computerName, networkStatus;
    private LinearLayout connectionInfo, homeActions;
    private TextView lastConnectionSummary, lastConnectionHint, networkDetails;
    private TextView shortcutsState;
    private Runnable refreshTabletSettings;
    private TextView deviceState, detailsState, detailsFeedback, previewCaption;
    private ImageView homePreview, detailsPreview;
    private View deviceStateDot;
    private boolean computerOnline, lastOperationFailed;
    private boolean presenceChecking;
    private long presenceValidUntil, nextPresenceAt, operationGeneration;
    private String presenceNetwork = "", mediaState = "", presenceHost = "";
    private volatile HubSessionCoordinator presenceCoordinator;
    private EditText hosts, invitation;
    private FrameLayout pageRoot;
    private RadioGroup provider;
    private EditText providerServer, providerManual;
    private TextView providerSaved, providerMessage;
    private LinearLayout providerServerPanel, providerManualPanel, remoteAccount;
    private LinearLayout content, peerList, bindingForm;
    private FrameLayout pageSlot;
    private HubNavigation navigation;
    private final List<Button> actions = new ArrayList<>();
    private boolean busy, foreground, networkChecking;
    private volatile HubSessionCoordinator activeCoordinator;
    private Button cancelConnection, applyProvider, failureDetails;
    private Button loginAccountButton,
            authorizationButton,
            copyAuthorizationButton,
            connectNetworkButton,
            disconnectNetworkButton,
            logoutAccountButton;
    private TextView bindingSummary;
    private TextView bindingFeedback, accountFeedback;
    private Button nearbyButton, manualButton;
    private LinearLayout manualAddress;
    private AlertDialog nearbyDialog, bindingDialog;
    private EditText bindingAddressInput, bindingCodeInput;
    private boolean renderingProvider;
    private boolean providerChoicePending;
    private int accountParentPage;
    private boolean fullBindingOpen;
    private Object pageBack;
    private android.widget.PopupWindow homeMenu;
    private boolean returningFromFiles;
    private volatile HubLocalBinding localBinding;
    private final java.util.concurrent.atomic.AtomicBoolean cancelLocalBinding =
            new java.util.concurrent.atomic.AtomicBoolean();
    private AlertDialog receiverDialog;
    private String receiverDialogId = "";
    private final List<View> modeActions = new ArrayList<>();
    private String authorizationUrl = "";
    private EmbeddedNetwork network;
    private java.util.concurrent.atomic.AtomicBoolean loginRequest;
    private java.util.concurrent.atomic.AtomicBoolean loginConnectRequest;
    private String browserLoginRevision;
    private boolean loginVpnConsent, loginTunnelStarting, loginPollInFlight;
    private boolean loginBrowserOpen, loginReadyNotified;
    private long loginPollUntil;
    private final Runnable loginPoll = this::pollBrowserLogin;
    private Button cancelNetworkLoginButton;
    private volatile FallbackWait pendingFallback;
    private boolean revealNetworkDetails, showOfflinePeers;
    private EmbeddedNetwork.Status lastNetworkState;
    private int currentPage, selectedOrientationIndex;
    private boolean pageShown;

    static final class FallbackWait {
        final CountDownLatch done = new CountDownLatch(1);
        volatile List<String> hosts = Collections.emptyList();
        volatile Exception error;
        volatile boolean completed;
        HubConnectBudget budget;
        HubSessionCoordinator owner;
        EmbeddedNetwork.Status networkState;
        boolean trySavedFirst;
    }

    private void refreshPalette() {
        ACCENT = HubTheme.primary(this);
        ACCENT_DARK = HubTheme.accent(this);
        TEXT = HubTheme.text(this);
        MUTED = HubTheme.muted(this);
        BACKGROUND = HubTheme.background(this);
        SURFACE = HubTheme.surface(this);
        BORDER = HubTheme.border(this);
        FIELD = HubTheme.field(this);
        SELECTED = HubTheme.selected(this);
        SUCCESS = HubTheme.success(this);
        WARNING = HubTheme.warning(this);
        DANGER = HubTheme.danger(this);
        ON_ACCENT = HubTheme.onAccent(this);
        RIPPLE = HubTheme.ripple(this);
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        int flags = HubTheme.isDark(this) ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !HubTheme.isDark(this))
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        getWindow().getDecorView().setSystemUiVisibility(flags);
        HubStreamUi.keepColors(getWindow().getDecorView());
        applyWindowSurface();
    }

    /** Keep activity transitions on the same themed surface instead of the platform black window. */
    private void applyWindowSurface() {
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(BACKGROUND));
        getWindow().getDecorView().setBackgroundColor(BACKGROUND);
    }

    private void switchTheme(int mode) {
        View previous = pageRoot;
        android.graphics.Bitmap snapshot = null;
        if (!HubMotion.reduced(this)
                && previous != null
                && previous.getWidth() > 0
                && previous.getHeight() > 0) {
            float scale = Math.min(1f, 1280f / Math.max(previous.getWidth(), previous.getHeight()));
            snapshot =
                    android.graphics.Bitmap.createBitmap(
                            Math.max(1, Math.round(previous.getWidth() * scale)),
                            Math.max(1, Math.round(previous.getHeight() * scale)),
                            android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(snapshot);
            canvas.scale(scale, scale);
            previous.draw(canvas);
        }
        HubTheme.setMode(this, mode);
        refreshPalette();
        build();
        if (snapshot != null) {
            FrameLayout surface = pageRoot;
            android.graphics.drawable.BitmapDrawable cover =
                    new android.graphics.drawable.BitmapDrawable(getResources(), snapshot);
            cover.setGravity(Gravity.FILL);
            surface.setForeground(cover);
            android.animation.ValueAnimator fade = android.animation.ValueAnimator.ofInt(255, 0);
            fade.setDuration(180L);
            fade.setInterpolator(HubMotion.curve());
            fade.addUpdateListener(frame -> cover.setAlpha((int) frame.getAnimatedValue()));
            fade.addListener(
                    new android.animation.AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(android.animation.Animator animation) {
                            surface.setForeground(null);
                        }
                    });
            fade.start();
        }
    }

    private final Runnable poll =
            new Runnable() {
                @Override
                public void run() {
                    if (foreground) {
                        refreshNetwork();
                        refreshComputerPresence();
                        main.postDelayed(this, Game.isHubConnectionStopping() ? 500 : 3000);
                    }
                }
            };

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        HubNavigation.prepareWindow(this);
        store = new HubStore(this);
        updates = HubUpdates.get(this);
        network = EmbeddedNetwork.get(this);
        refreshPalette();
        if (state != null) {
            currentPage = state.getInt("hubPage", 0);
            accountParentPage = state.getInt("hubAccountParent", 0);
            browserLoginRevision = state.getString("hubBrowserLoginRevision");
            loginVpnConsent = state.getBoolean("hubLoginVpnConsent");
            loginTunnelStarting = state.getBoolean("hubLoginTunnelStarting");
            loginBrowserOpen = state.getBoolean("hubLoginBrowserOpen");
        }
        build();
        if (HubReceiverService.isEnabled(this) && store.bound())
            HubReceiverService.enable(this, true);
        handleReceiverIntent(getIntent());
        if (state == null && getIntent().hasExtra("HubPage"))
            showPage(getIntent().getIntExtra("HubPage", 0));
        if (getIntent().getBooleanExtra("HubReconnect", false)) {
            Intent reconnect = getIntent();
            main.post(() -> resumeSession(reconnect));
            setIntent(new Intent(this, HubActivity.class));
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleReceiverIntent(intent);
        if (intent.hasExtra("HubPage")) showPage(intent.getIntExtra("HubPage", 0));
        if (intent.getBooleanExtra("HubReconnect", false)) resumeSession(intent);
    }

    private void resumeSession(Intent intent) {
        HubSessionLease.Reconnect reconnect = HubSessionLease.takeReconnect(intent);
        if (reconnect == null) return;
        startSession(
                intent.getStringExtra("HubReconnectMode"),
                intent.getStringExtra("HubLink"),
                reconnect,
                intent.getIntExtra("HubOrientation", 0),
                intent.getStringExtra("HubRequestId"),
                intent.getIntExtra("HubTargetWidth", 0),
                intent.getIntExtra("HubTargetHeight", 0),
                intent.getIntExtra("HubTargetFps", 0),
                intent.getBooleanExtra("HubAutoRotate", false));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (returningFromFiles && pageSlot != null) {
            returningFromFiles = false;
            androidx.core.view.OneShotPreDrawListener.add(navigation.view, () -> navigation.arriveFrom(3));
            View selected = pageSlot.getFocusedChild();
            if (selected == null)
                for (int i = 0; i < pageSlot.getChildCount(); i++) {
                    if (pageSlot.getChildAt(i).getVisibility() == View.VISIBLE) {
                        selected = pageSlot.getChildAt(i);
                        break;
                    }
                }
            if (selected != null) HubMotion.pageIn(this, selected, false, false);
        }
        mediaState = "";
        nextPresenceAt = 0;
        renderDeviceState();
        refreshPreview();
        refreshShortcutsState();
        if (refreshTabletSettings != null) refreshTabletSettings.run();
        main.postDelayed(
                () -> {
                    if (foreground) refreshShortcutsState();
                },
                600);
        foreground = true;
        main.removeCallbacks(poll);
        main.post(poll);
        HubReceiverService.listen(this::showPcRequest);
        if (!busy && activeCoordinator == null) {
            store.put("sessionWasLaunched", "false");
            status.setVisibility(View.GONE);
            refreshBindingSummary();
            cancelConnection.setVisibility(View.GONE);
            refreshDiagnosticsCard();
            if (!hosts.hasFocus()) hosts.setText(bindingAddresses());
        }
        // Restore only a tunnel the user previously enabled; manual disconnect clears this flag.
        if (browserLoginRevision != null) {
            EmbeddedVpnService.clearLoginReady(this);
            loginBrowserOpen = loginReadyNotified = false;
            loginPollUntil = android.os.SystemClock.elapsedRealtime() + 25000;
            main.removeCallbacks(loginPoll);
            main.post(loginPoll);
        } else network.resumeIfNeeded(this::renderNetwork);
        main.removeCallbacks(checkAppUpdates);
        main.postDelayed(checkAppUpdates, 15000);
        if (hasWindowFocus()) showPickerStopNotice();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) showPickerStopNotice();
    }

    private void showPickerStopNotice() {
        if (!foreground || isFinishing() || isDestroyed()) return;
        String message = HubPickerWindow.consumeStopNotice(this, store);
        if (message != null)
            HubStreamUi.hubDialog(this)
                    .setTitle("远程桌面已断开")
                    .setMessage(message)
                    .setPositiveButton("知道了", null)
                    .show();
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        refreshPalette();
        build();
        showPage(currentPage);
    }

    @Override
    protected void onPause() {
        foreground = false;
        if (nearbyDialog != null) nearbyDialog.dismiss();
        if (bindingDialog != null) bindingDialog.dismiss();
        if (!loginBrowserOpen) main.removeCallbacks(loginPoll);
        cancelLocalBinding.set(true);
        if (localBinding != null) localBinding.cancel();
        if (presenceCoordinator != null) presenceCoordinator.cancel();
        HubReceiverService.listen(null);
        dismissPcRequest();
        main.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (loginRequest != null) loginRequest.set(true);
        EmbeddedVpnService.clearLoginReady(this);
        main.removeCallbacks(loginPoll);
        if (Build.VERSION.SDK_INT >= 33 && pageBack != null) Api33Back.unregister(this, pageBack);
        main.removeCallbacks(checkAppUpdates);
        HubUpdates.setPreparing(false);
        if (activeCoordinator != null) activeCoordinator.cancel();
        if (presenceCoordinator != null) presenceCoordinator.cancel();
        presenceProbe.close();
        dismissPcRequest();
        FallbackWait pending = pendingFallback;
        if (pending != null)
            completeFallback(pending, Collections.emptyList(), new java.io.IOException("连接界面已关闭。"));
        worker.shutdown();
        main.removeCallbacks(poll);
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putInt("hubPage", currentPage);
        state.putInt("hubAccountParent", accountParentPage);
        state.putString("hubBrowserLoginRevision", browserLoginRevision);
        state.putBoolean("hubLoginVpnConsent", loginVpnConsent);
        state.putBoolean("hubLoginTunnelStarting", loginTunnelStarting);
        state.putBoolean("hubLoginBrowserOpen", loginBrowserOpen);
        super.onSaveInstanceState(state);
    }

    @Override
    public void onBackPressed() {
        if (homeMenu != null) {
            homeMenu.dismiss();
            homeMenu = null;
            return;
        }
        if (currentPage == 6) {
            showPage(0);
            return;
        }
        if (currentPage == 5) {
            showPage(2);
            return;
        }
        if (currentPage == 4) {
            showPage(accountParentPage);
            return;
        }
        if (currentPage != 0) {
            showPage(0);
            return;
        }
        // Keep the root page visible instead of returning to the app that launched this task.
    }

    private static final class Api33Back {
        static Object register(Activity activity, Runnable action) {
            android.window.OnBackInvokedCallback callback = action::run;
            activity.getOnBackInvokedDispatcher()
                    .registerOnBackInvokedCallback(
                            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            return callback;
        }

        static void unregister(Activity activity, Object callback) {
            activity.getOnBackInvokedDispatcher()
                    .unregisterOnBackInvokedCallback(
                            (android.window.OnBackInvokedCallback) callback);
        }
    }

    private void openAccount() {
        accountParentPage = currentPage == 1 || currentPage == 2 ? currentPage : 0;
        showPage(4);
    }

    private void pageHeader(LinearLayout parent, String title, String backLabel) {
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        android.widget.ImageButton back = new android.widget.ImageButton(this);
        back.setImageResource(R.drawable.ic_hub_back);
        back.setImageTintList(android.content.res.ColorStateList.valueOf(TEXT));
        back.setContentDescription(backLabel);
        back.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable feedback = new GradientDrawable();
        feedback.setColor(Color.WHITE);
        back.setBackground(
                new RippleDrawable(
                        android.content.res.ColorStateList.valueOf(RIPPLE), null, feedback));
        back.setOnClickListener(v -> onBackPressed());
        header.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView heading = label(title, 24, TEXT);
        heading.setTypeface(null, Typeface.BOLD);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setIncludeFontPadding(false);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        parent.addView(header, new LinearLayout.LayoutParams(-1, -2));
        gap(parent, 8);
    }

    private TextView pageFeedback(LinearLayout parent) {
        TextView feedback = label("", 14, TEXT);
        feedback.setVisibility(View.GONE);
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        parent.addView(feedback, new LinearLayout.LayoutParams(-1, -2));
        return feedback;
    }

    private int dp(int value) {
        return HubUiKit.dp(this, value);
    }

    LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    TextView label(String text, int size, int color) {
        return HubUiKit.label(this, text, size, color, 4);
    }

    /**
     * Spinner rows use the platform theme by default.  On some device themes that
     * resolves to an unreadable foreground on the Hub surface, making the
     * selected value and popup options effectively unreadable.  Keep both states
     * on the Hub palette so the settings controls have a stable contrast.
     */
    private final class HubSpinnerAdapter extends ArrayAdapter<String> {
        private static final int FIELD_HEIGHT_DP = 56;
        private static final int OPTION_HEIGHT_DP = 64;
        private int selectedPosition;

        HubSpinnerAdapter(String[] values) {
            super(HubActivity.this, android.R.layout.simple_spinner_item, values);
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        }

        void setSelectedPosition(int position) {
            selectedPosition = Math.max(0, position);
            notifyDataSetChanged();
        }

        private View styleRow(View view, int position, boolean dropdown) {
            if (!(view instanceof TextView)) return view;
            TextView row = (TextView) view;
            boolean selected = position == selectedPosition;
            row.setTextColor(dropdown && selected ? ACCENT_DARK : TEXT);
            row.setTextSize(15);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setIncludeFontPadding(true);
            row.setSingleLine(true);
            row.setEllipsize(TextUtils.TruncateAt.END);
            if (dropdown) {
                GradientDrawable option = new GradientDrawable();
                option.setColor(selected ? SELECTED : SURFACE);
                option.setCornerRadius(dp(8));
                option.setStroke(dp(1), selected ? ACCENT_DARK : BORDER);
                row.setBackground(option);
                row.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
                row.setMinHeight(dp(OPTION_HEIGHT_DP));
                row.setPadding(dp(16), 0, dp(16), 0);
                row.setCompoundDrawablesRelativeWithIntrinsicBounds(
                        selected ? R.drawable.ic_check : 0, 0, 0, 0);
                if (selected)
                    row.setCompoundDrawableTintList(
                            android.content.res.ColorStateList.valueOf(ACCENT_DARK));
            } else {
                // The Spinner owns the field border. Keeping the adapter row
                // transparent prevents a second, misaligned border around the
                // selected value while retaining the same 56dp touch target.
                row.setBackgroundColor(Color.TRANSPARENT);
                row.setTypeface(null, Typeface.NORMAL);
                row.setMinHeight(dp(FIELD_HEIGHT_DP));
                row.setPadding(dp(16), 0, dp(12), 0);
                row.setCompoundDrawablePadding(dp(8));
                row.setCompoundDrawablesRelativeWithIntrinsicBounds(
                        0, 0, R.drawable.ic_spinner_chevron, 0);
            }
            if (dropdown) {
                row.setContentDescription(getItem(position));
            }
            return row;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            return styleRow(super.getView(position, convertView, parent), position, false);
        }

        @Override
        public View getDropDownView(int position, View convertView, ViewGroup parent) {
            return styleRow(super.getDropDownView(position, convertView, parent), position, true);
        }
    }

    private Spinner styledSpinner(String[] values, String description) {
        Spinner view = new Spinner(this, Spinner.MODE_DROPDOWN);
        view.setAdapter(spinnerAdapter(values));
        view.setBackground(HubGlass.field(this));
        view.setPadding(0, 0, 0, 0);
        view.setMinimumHeight(dp(HubSpinnerAdapter.FIELD_HEIGHT_DP));
        view.setContentDescription(description);
        view.setDropDownWidth(-1);
        view.setDropDownVerticalOffset(dp(4));
        view.setDropDownHorizontalOffset(0);
        view.setPopupBackgroundDrawable(new HubGlass(this, HubTheme.CONTROL_RADIUS).veil());
        view.setElevation(0);
        view.setStateListAnimator(null);
        return view;
    }

    private HubSpinnerAdapter spinnerAdapter(String[] values) {
        return new HubSpinnerAdapter(values);
    }

    private void markSpinnerSelection(Spinner spinner, int position) {
        if (spinner.getAdapter() instanceof HubSpinnerAdapter) {
            ((HubSpinnerAdapter) spinner.getAdapter()).setSelectedPosition(position);
        }
    }

    private TextView settingLabel(LinearLayout parent, String text, int size, int topMargin) {
        TextView view = label(text, size, size >= 16 ? TEXT : MUTED);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(topMargin);
        parent.addView(view, params);
        return view;
    }

    private void gap(LinearLayout parent, int height) {
        View gap = new View(this);
        parent.addView(gap, new LinearLayout.LayoutParams(1, dp(height)));
    }

    LinearLayout card(String title) {
        LinearLayout section = column();
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.bottomMargin = dp(16);
        content.addView(section, size);
        if (!title.isEmpty()) {
            TextView heading = label(title, 13, MUTED);
            heading.setTypeface(null, Typeface.BOLD);
            LinearLayout.LayoutParams headingSize = new LinearLayout.LayoutParams(-1, -2);
            headingSize.topMargin = dp(8);
            headingSize.bottomMargin = dp(8);
            section.addView(heading, headingSize);
        }
        LinearLayout card = column();
        card.setPadding(dp(16), dp(8), dp(16), dp(8));
        card.setBackground(new HubGlass(this, HubTheme.CARD_RADIUS));
        HubEdge.attach(card, HubTheme.CARD_RADIUS);
        HubUiKit.lift(card, 3);
        section.addView(card, new LinearLayout.LayoutParams(-1, -2));
        return card;
    }

    private LinearLayout nestedCard(String title) {
        LinearLayout card = column();
        card.setPadding(0, dp(12), 0, dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.TRANSPARENT);
        card.setBackground(bg);
        TextView heading = label(title, 14, TEXT);
        heading.setTypeface(null, Typeface.BOLD);
        card.addView(heading);
        gap(card, 6);
        return card;
    }

    private LinearLayout insetGroup(String title) {
        LinearLayout group = column();
        group.setPadding(0, dp(10), 0, dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.TRANSPARENT);
        group.setBackground(bg);
        TextView heading = label(title, 16, TEXT);
        heading.setTypeface(null, Typeface.BOLD);
        group.addView(heading);
        return group;
    }

    View settingLink(
            LinearLayout parent, String title, String detail, View.OnClickListener action) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));
        HubButtons.rowFeedback(row);
        LinearLayout text = column();
        text.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = label(title, 15, TEXT);
        heading.setTypeface(null, Typeface.BOLD);
        text.addView(heading);
        TextView secondary = label(detail == null ? "" : detail, 12, MUTED);
        secondary.setVisibility(View.GONE);
        text.addView(secondary);
        row.addView(text, new LinearLayout.LayoutParams(0, -2, 1));
        TextView arrow = label("›", 24, MUTED);
        arrow.setGravity(Gravity.CENTER);
        arrow.setIncludeFontPadding(false);
        arrow.setContentDescription(title + "，打开");
        row.addView(arrow, new LinearLayout.LayoutParams(dp(32), dp(40)));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(8);
        parent.addView(row, size);
        row.setMinimumHeight(dp(56));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(action);
        modeActions.add(row);
        return row;
    }

    View choiceSetting(
            LinearLayout parent,
            String title,
            String[] values,
            int selected,
            java.util.function.IntConsumer changed) {
        return choiceSetting(parent, title, values, selected, changed, null);
    }

    View choiceSetting(
            LinearLayout parent,
            String title,
            String[] values,
            int selected,
            java.util.function.IntConsumer changed,
            String note) {
        final int[] choice = {Math.max(0, Math.min(values.length - 1, selected))};
        return choiceSetting(parent, title, values, () -> choice[0], which -> {
            choice[0] = which;
            changed.accept(which);
        }, note);
    }

    View choiceSetting(LinearLayout parent, String title, String[] values,
                       java.util.function.IntSupplier selected, java.util.function.IntConsumer changed, String note) {
        final View[] holder = new View[1];
        holder[0] =
                settingLink(
                        parent,
                        title,
                        "",
                        v -> {
                            AlertDialog.Builder dialog =
                                    HubStreamUi.hubDialog(this).setTitle(title);
                            if (note != null)
                                dialog.setNeutralButton(
                                        "说明",
                                        (d, w) ->
                                                HubStreamUi.hubDialog(this)
                                                        .setTitle(title)
                                                        .setMessage(note)
                                                        .setPositiveButton("取消", null)
                                                        .show());
                            dialog.setSingleChoiceItems(
                                            values,
                                            selected.getAsInt(),
                                            (d, which) -> {
                                                settingValue(holder[0], values[which]);
                                                d.dismiss();
                                                changed.accept(which);
                                            })
                                    .setNegativeButton("取消", null)
                                    .show();
                        });
        settingValue(holder[0], values[selected.getAsInt()]);
        return holder[0];
    }

    void settingValue(View row, String value) {
        TextView current = settingSummary(row);
        current.setText(value);
        current.setVisibility(View.VISIBLE);
        LinearLayout text = (LinearLayout) current.getParent();
        row.setContentDescription(((TextView) text.getChildAt(0)).getText() + "，" + value);
    }

    static TextView settingSummary(View row) {
        LinearLayout text = (LinearLayout) ((LinearLayout) row).getChildAt(0);
        return (TextView) text.getChildAt(1);
    }

    private View moduleCell(String title, String glyph, boolean primary, View.OnClickListener action) {
        LinearLayout cell = column();
        cell.setGravity(Gravity.CENTER);
        cell.setPadding(dp(6), dp(9), dp(6), dp(8));
        cell.setBackground(HubButtons.background(this, primary, false));
        HubUiKit.lift(cell, primary ? 5 : 3);
        HubMotion.tapFeedback(cell);
        modeActions.add(cell);
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(new HubControlGlyph(glyph, primary ? ON_ACCENT : ACCENT_DARK, dp(23)));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        cell.addView(icon, new LinearLayout.LayoutParams(dp(26), dp(26)));
        TextView name = label(title, 14, primary ? ON_ACCENT : ACCENT_DARK);
        name.setDuplicateParentStateEnabled(true);
        name.setGravity(Gravity.CENTER);
        name.setTypeface(null, Typeface.BOLD);
        LinearLayout.LayoutParams labelSize = new LinearLayout.LayoutParams(-2, -2);
        labelSize.topMargin = dp(5);
        cell.addView(name, labelSize);
        cell.setMinimumHeight(dp(80));
        cell.setClickable(true);
        cell.setFocusable(true);
        cell.setOnClickListener(action);
        HubEdge.attach(cell, HubTheme.CONTROL_RADIUS);
        return cell;
    }

    private LinearLayout moduleRow(LinearLayout parent, View... items) {
        HubWindowLayout.ActionRow row = new HubWindowLayout.ActionRow(this, 160, 8);
        row.setClipChildren(false);
        for (View item : items) row.addView(item);
        parent.addView(row, new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private Button button(
            LinearLayout parent, String title, boolean primary, View.OnClickListener action) {
        Button v = new Button(this);
        v.setText(title);
        HubButtons.apply(v, primary);
        v.setMinHeight(dp(52));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(8);
        parent.addView(v, size);
        v.setOnClickListener(action);
        actions.add(v);
        return v;
    }

    private Button compactButton(LinearLayout parent, String title, View.OnClickListener action) {
        Button v = new Button(this);
        HubButtons.apply(v, false);
        v.setText(title);
        v.setTextSize(14);
        v.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
        size.topMargin = dp(8);
        parent.addView(v, size);
        v.setOnClickListener(action);
        actions.add(v);
        return v;
    }

    Button textButton(LinearLayout parent, String title, int color, View.OnClickListener action) {
        Button v = new Button(this);
        v.setStateListAnimator(null);
        v.setElevation(0);
        v.setText(title);
        v.setTextSize(14);
        v.setAllCaps(false);
        v.setTextColor(color);
        v.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        v.setMinHeight(dp(48));
        v.setPadding(0, 0, 0, 0);
        v.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(6);
        parent.addView(v, size);
        v.setOnClickListener(action);
        actions.add(v);
        return v;
    }

    EditText field(LinearLayout parent, String title, String hint, boolean multiLine) {
        TextView name = label(title, 14, MUTED);
        LinearLayout.LayoutParams ns = new LinearLayout.LayoutParams(-1, -2);
        ns.topMargin = dp(12);
        parent.addView(name, ns);
        EditText field = new EditText(this);
        field.setTextColor(TEXT);
        field.setHintTextColor(MUTED);
        field.setTextSize(15);
        field.setHint(hint);
        field.setPadding(dp(12), dp(12), dp(12), dp(12));
        field.setSingleLine(!multiLine);
        field.setInputType(
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                        | (multiLine
                                ? InputType.TYPE_TEXT_FLAG_MULTI_LINE
                                : InputType.TYPE_TEXT_VARIATION_URI));
        field.setBackground(HubGlass.field(this));
        field.setMinHeight(dp(multiLine ? 96 : 52));
        LinearLayout.LayoutParams fs = new LinearLayout.LayoutParams(-1, -2);
        fs.topMargin = dp(6);
        parent.addView(field, fs);
        return field;
    }

    private ScrollView pageScroll(LinearLayout page) {
        return pageScroll(page, 720);
    }

    private ScrollView pageScroll(LinearLayout page, int maxDp) {
        return pageScroll(page, maxDp, false);
    }

    private ScrollView pageScroll(LinearLayout page, int maxDp, boolean balanceHome) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setFocusableInTouchMode(true);
        scroll.setDescendantFocusability(android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        FrameLayout centered = new FrameLayout(this);
        scroll.addView(centered, new ScrollView.LayoutParams(-1, -2));
        HubWindowLayout layout = HubWindowLayout.of(this);
        scroll.setPadding(0, 0, 0, dp(HubNavigation.dockInset(layout)));
        scroll.setClipToPadding(false);
        page.setPadding(
                dp(layout.pageInsetDp()),
                dp(layout.compact() ? 16 : 24),
                dp(layout.pageInsetDp()),
                dp(32));
        scroll.setVerticalScrollBarEnabled(false);
        int width = dp(Math.max(1, Math.min(layout.widthDp - layout.railWidthDp(), maxDp)));
        int gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        centered.addView(page, new FrameLayout.LayoutParams(width, -2, gravity));
        return scroll;
    }

    private Rect windowBounds() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            return new Rect(getWindowManager().getCurrentWindowMetrics().getBounds());
        Point point = new Point();
        getWindowManager().getDefaultDisplay().getSize(point);
        return new Rect(0, 0, point.x, point.y);
    }

    private void showPage(int pageIndex) {
        if (pageSlot == null || pageIndex < 0 || pageIndex > 6 || pageIndex == 3) return;
        if (pageIndex != 1 && nearbyDialog != null) nearbyDialog.dismiss();
        boolean entering = !pageShown || currentPage != pageIndex;
        View previous = pageShown ? pageSlot.getChildAt(pageSlotIndex(currentPage)) : null;
        boolean forward = pageIndex > currentPage;
        currentPage = pageIndex;
        View selected = pageSlot.getChildAt(pageSlotIndex(pageIndex));
        for (int i = 0; i < pageSlot.getChildCount(); i++) {
            View child = pageSlot.getChildAt(i);
            if (child != selected && child != previous) HubMotion.hideImmediately(child);
        }
        if (entering) {
            HubAurora.noteInteraction(this);
            if (previous != null && previous != selected) {
                // Translucent pages must not overlap during rail navigation.
                if (HubWindowLayout.of(this).railWidthDp() > 0) HubMotion.hideImmediately(previous);
                else HubMotion.pageOut(previous, forward);
            }
            selected.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
            selected.setZ(1f);
            if (previous != null && previous != selected) previous.setZ(0f);
            boolean subpage = pageIndex == 1 || pageIndex >= 4;
            HubMotion.pageIn(this, selected, subpage, pageIndex == 6);
            if (selected instanceof ScrollView) {
                View frame = ((ScrollView) selected).getChildAt(0);
                if (frame instanceof FrameLayout
                        && ((FrameLayout) frame).getChildAt(0) instanceof LinearLayout)
                    HubMotion.cardsIn((LinearLayout) ((FrameLayout) frame).getChildAt(0));
                if (pageIndex == 0) HubMotion.actionRailIn(homeActions);
            }
        }
        pageShown = true;
        selected.requestFocus();
        if (navigation != null) navigation.select(navigationPage(pageIndex));
        if (Build.VERSION.SDK_INT >= 33) {
            if (pageBack == null) pageBack = Api33Back.register(this, this::onBackPressed);
        }
        if (pageIndex == 2) refreshShortcutsState();
    }

    private static int pageSlotIndex(int page) {
        return page == 6 ? 5 : page == 4 ? 3 : page == 5 ? 4 : page;
    }

    private int navigationPage(int page) {
        return page == 6 ? 0 : page == 4 ? accountParentPage : page == 5 ? 2 : page;
    }

    private void build() {
        if (nearbyDialog != null) nearbyDialog.dismiss();
        pageShown = false;
        actions.clear();
        modeActions.clear();
        FrameLayout page = HubAurora.root(this);
        pageRoot = page;
        page.setFocusableInTouchMode(true);
        page.setBackgroundColor(BACKGROUND);
        setContentView(page);
        page.requestFocus();
        pageSlot = new FrameLayout(this);
        LinearLayout home = column(),
                connection = column(),
                settings = column(),
                accountPage = column(),
                advancedPage = column(),
                devicePage = column();
        pageSlot.addView(pageScroll(home), new FrameLayout.LayoutParams(-1, -1));
        pageSlot.addView(pageScroll(connection), new FrameLayout.LayoutParams(-1, -1));
        pageSlot.addView(pageScroll(settings), new FrameLayout.LayoutParams(-1, -1));
        pageSlot.addView(pageScroll(accountPage), new FrameLayout.LayoutParams(-1, -1));
        pageSlot.addView(pageScroll(advancedPage), new FrameLayout.LayoutParams(-1, -1));
        pageSlot.addView(pageScroll(devicePage), new FrameLayout.LayoutParams(-1, -1));
        navigation =
                new HubNavigation(
                        this,
                        pageSlot,
                        navigationPage(currentPage),
                        index -> {
                            if (index == 3) openFiles();
                            else showPage(index);
                        });
        page.addView(navigation.view, new FrameLayout.LayoutParams(-1, -1));

        buildHomePage(home);
        buildBindingPage(connection);
        buildAccountPage(accountPage);
        buildSettingsPage(settings);
        buildAudioVideoPage(advancedPage);
        buildDevicePage(devicePage);
        refreshPreview();
        renderDeviceState();
        showPage(currentPage);
        setBusy(busy);
    }

    void rebuildLayout() {
        if (!isFinishing() && (Build.VERSION.SDK_INT < 17 || !isDestroyed())) build();
    }

    private void openFiles() {
        returningFromFiles = true;
        HubFilesActivity.open(this, navigationPage(currentPage));
    }

    private void buildWelcome() {
        LinearLayout welcome = card("");
        welcome.setPadding(dp(16), dp(16), dp(16), dp(16));
        welcome.addView(label("1　电脑端点「绑定设备」", 16, TEXT));
        gap(welcome, 8);
        welcome.addView(label("2　查找附近电脑，输入 6 位短码", 16, TEXT));
        gap(welcome, 8);
        welcome.addView(label("3　核对校验码，在电脑确认", 16, TEXT));
        gap(welcome, 8);
        button(welcome, "添加电脑", true, v -> showPage(1));
    }

    private void buildHomePage(LinearLayout home) {
        content = home;
        LinearLayout homeHeader = new LinearLayout(this);
        homeHeader.setGravity(Gravity.CENTER_VERTICAL);
        boolean bound = store.bound();
        TextView title = label(bound ? "全部设备" : "InPalm", 24, TEXT);
        title.setTypeface(null, Typeface.BOLD);
        homeHeader.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button add =
                textButton(
                        homeHeader,
                        HubWindowLayout.of(this).compact() ? "+" : "+ 添加电脑",
                        ACCENT_DARK,
                        v -> showPage(1));
        add.setContentDescription("添加电脑");
        add.setGravity(Gravity.CENTER);
        add.setLayoutParams(
                new LinearLayout.LayoutParams(
                        HubWindowLayout.of(this).compact() ? dp(48) : -2, dp(48)));
        Button more =
                textButton(
                        homeHeader,
                        "⋯",
                        TEXT,
                        v -> {
                            if (homeMenu != null) homeMenu.dismiss();
                            LinearLayout menuContent = column();
                            menuContent.setPadding(dp(10), dp(6), dp(10), dp(6));
                            menuContent.setBackground(new HubGlass(this, 16).veil());
                            android.widget.PopupWindow menu =
                                    new android.widget.PopupWindow(menuContent, dp(168), -2, true);
                            menu.setBackgroundDrawable(
                                    new android.graphics.drawable.ColorDrawable(
                                            android.graphics.Color.TRANSPARENT));
                            menu.setOutsideTouchable(true);
                            menu.setElevation(HubMotion.reduced(this) ? 0 : dp(6));
                            menu.setAnimationStyle(
                                    HubMotion.reduced(this) ? 0 : R.style.HubDialogMotion);
                            textButton(
                                    menuContent,
                                    "连接诊断",
                                    TEXT,
                                    item -> {
                                        menu.dismiss();
                                        showConnectionDiagnostics();
                                    });
                            homeMenu = menu;
                            menu.setOnDismissListener(
                                    () -> {
                                        if (homeMenu == menu) homeMenu = null;
                                    });
                            menu.showAsDropDown(v, 0, 0, Gravity.END);
                            HubMotion.popupIn(this, menuContent);
                        });
        more.setContentDescription("更多");
        more.setGravity(Gravity.CENTER);
        more.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
        ((LinearLayout.LayoutParams) more.getLayoutParams()).setMarginStart(dp(8));
        HubButtons.apply(add, false);
        HubButtons.apply(more, false);
        if (HubWindowLayout.of(this).compact()) add.setTextSize(22);
        more.setTextSize(20);
        if (!bound) add.setVisibility(View.GONE);
        // Keep the usual 48dp target, but allow the line box to grow with accessibility text.
        add.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
        if (HubWindowLayout.of(this).compact()) add.setPadding(0, dp(8), 0, dp(8));
        more.setPadding(0, 0, 0, 0);
        home.addView(homeHeader, new LinearLayout.LayoutParams(-1, -2));
        if (!bound) {
            gap(home, 16);
            buildWelcome();
        }
        HubHomeDeviceView device =
                new HubHomeDeviceView(
                        this,
                        home,
                        store.get("deviceName", store.bound() ? "我的电脑" : "未绑定电脑"),
                        TEXT,
                        MUTED,
                        SELECTED,
                        ACCENT_DARK,
                        () -> showPage(6));
        LinearLayout computer = device.computer;
        if (!bound) computer.setVisibility(View.GONE);
        homePreview = device.preview;
        computerName = device.computerName;
        deviceStateDot = device.stateDot;
        deviceState = device.state;
        gap(computer, 16);
        computer.setOnClickListener(v -> showPage(6));
        computer.setFocusable(true);
        homeActions = moduleRow(
                computer,
                moduleCell("远程桌面", "screen", true, v -> startSession("remote", "auto", 0)),
                moduleCell("用作副屏", "windows", false, v -> connectTablet(false)),
                moduleCell("文件与传图", "file", false, v -> openFiles()));

        status = label("", 14, TEXT);
        status.setPadding(0, dp(8), 0, 0);
        status.setVisibility(View.GONE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        (bound ? computer : home).addView(status);
        renderDeviceState();
        cancelConnection =
                button(
                        computer,
                        "取消连接",
                        false,
                        v -> {
                            HubSessionCoordinator coordinator = activeCoordinator;
                            if (coordinator != null) {
                                coordinator.cancel();
                                showProgress("正在取消并还原电脑显示…");
                                cancelConnection.setEnabled(false);
                            }
                        });
        cancelConnection.setVisibility(View.GONE);
        connectionInfo = column();
        computer.addView(connectionInfo);
        gap(connectionInfo, 16);
        View connectionDivider = new View(this);
        connectionDivider.setBackgroundColor(BORDER);
        connectionInfo.addView(connectionDivider, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout issue = new HubWindowLayout.ActionRow(this, 120, 8);
        issue.setGravity(Gravity.CENTER_VERTICAL);
        connectionInfo.addView(issue, -1, -2);
        lastConnectionSummary = label("", 14, WARNING);
        lastConnectionSummary.setTypeface(null, Typeface.BOLD);
        issue.addView(lastConnectionSummary);
        failureDetails = textButton(issue, "查看连接诊断 ›", ACCENT_DARK, v -> showConnectionDiagnostics());
        failureDetails.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        lastConnectionHint = label("", 14, TEXT);
        lastConnectionHint.setPadding(0, 0, 0, dp(8));
        connectionInfo.addView(lastConnectionHint);
        refreshDiagnosticsCard();
        for (HubBindings.Device saved : store.bindings()) {
            if (saved.active) continue;
            HubHomeDeviceView other = new HubHomeDeviceView(this, home, saved.name, TEXT, MUTED,
                    SELECTED, ACCENT_DARK, () -> selectComputer(saved.id));
            other.state.setText("已保存");
            other.computer.setContentDescription("切换至 " + saved.name);
            other.computer.getChildAt(0).setContentDescription("切换至 " + saved.name);
            other.computer.setOnClickListener(v -> selectComputer(saved.id));
            other.computer.setFocusable(true);
        }
    }

    private boolean canChangeComputer() {
        if (busy || activeCoordinator != null || HubFileService.busy()
                || Game.isHubConnectionStopping() || HubSessionLease.bindingChangeBlocked(this)) {
            showProgress("请先结束当前连接或文件传输；若上次收尾未完成，请重连当前电脑后再切换。");
            return false;
        }
        return true;
    }

    private void resetComputerViews() {
        if (presenceCoordinator != null) presenceCoordinator.cancel();
        computerOnline = false;
        presenceValidUntil = 0;
        nextPresenceAt = 0;
        presenceHost = "";
        mediaState = "";
        lastOperationFailed = false;
        if (receiverDialog != null) receiverDialog.dismiss();
        receiverDialogId = "";
        currentPage = 0;
        build();
    }

    private void selectComputer(String id) {
        if (!canChangeComputer()) return;
        try {
            store.selectBinding(id);
        } catch (IllegalArgumentException | IllegalStateException error) {
            showProgress(error.getMessage());
            return;
        }
        resetComputerViews();
    }

    private void buildBindingPage(LinearLayout connection) {
        content = connection;
        pageHeader(connection, "添加电脑", "返回全部设备");
        bindingFeedback = pageFeedback(connection);
        buildAddressBinding();
        bindingForm = card("");
        TextView heading = label("使用完整绑定码", 16, TEXT);
        heading.setTypeface(null, Typeface.BOLD);
        bindingForm.addView(heading);
        bindingForm.addView(label("旧版共享绑定无需短码，无法单独撤销，请勿转发。", 14, MUTED));
        hosts = field(bindingForm, "电脑地址", "输入电脑地址", false);
        hosts.setId(View.generateViewId());
        hosts.setContentDescription("电脑地址");
        hosts.setText(bindingAddresses());
        invitation = field(bindingForm, "电脑端设备绑定码", "粘贴电脑端显示的绑定码", true);
        invitation.setContentDescription("电脑端设备绑定码");
        invitation.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        button(bindingForm, "验证并绑定", true, v -> bindComputer());
        Button remote = textButton(connection, "设置异地连接 ›", ACCENT_DARK, v -> openAccount());
        remote.setGravity(Gravity.CENTER);
        ((LinearLayout.LayoutParams) remote.getLayoutParams()).topMargin = 0;
        refreshBindingSummary();
    }

    private void buildAccountPage(LinearLayout accountPage) {
        content = accountPage;
        pageHeader(accountPage, "账号与连接", "返回上一级");
        accountFeedback = pageFeedback(accountPage);
        buildProviderCard();
        LinearLayout account = card("异地连接");
        networkStatus = label("正在读取异地网络状态…", 14, MUTED);
        account.addView(networkStatus);
        networkDetails = label("", 14, TEXT);
        networkDetails.setPadding(dp(12), dp(9), dp(12), dp(9));
        networkDetails.setMinHeight(dp(48));
        networkDetails.setGravity(Gravity.CENTER_VERTICAL);
        networkDetails.setClickable(true);
        networkDetails.setFocusable(true);
        GradientDrawable networkDetailBg = new GradientDrawable();
        networkDetailBg.setColor(FIELD);
        networkDetailBg.setCornerRadius(dp(8));
        networkDetails.setBackground(networkDetailBg);
        networkDetails.setVisibility(View.GONE);
        networkDetails.setOnClickListener(
                v -> {
                    revealNetworkDetails = !revealNetworkDetails;
                    renderNetworkDetails(lastNetworkState);
                });
        account.addView(networkDetails);
        remoteAccount = column();
        account.addView(remoteAccount);
        loginAccountButton = button(remoteAccount, "登录连接账号", false, v -> loginAccount());
        cancelNetworkLoginButton = button(remoteAccount, "取消等待授权", false, v -> {
            endBrowserLogin("已停止等待，已保存的账号不受影响。可重新登录或连接。");
        });
        authorizationButton = button(remoteAccount, "打开账号授权页", false, v -> openAuthorization());
        copyAuthorizationButton =
                button(
                        remoteAccount,
                        "复制授权链接",
                        false,
                        v -> {
                            if (authorizationUrl.isEmpty()) {
                                showProgress("请先获取授权地址。");
                                return;
                            }
                            ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                                    .setPrimaryClip(
                                            ClipData.newPlainText("InPalm账号授权", authorizationUrl));
                            showProgress("授权链接已复制。请在浏览器里打开，完成授权后回到 InPalm。");
                        });
        connectNetworkButton =
                button(
                        remoteAccount,
                        "连接异地网络",
                        true,
                        v -> {
                            Intent consent = network.prepareVpn();
                            if (consent != null) startActivityForResult(consent, 81);
                            else network.connect(this::renderNetwork);
                        });
        disconnectNetworkButton =
                button(
                        remoteAccount,
                        "断开异地网络",
                        false,
                        v -> { endBrowserLogin(null); network.disconnect(this::renderNetwork); });
        logoutAccountButton =
                button(
                        account,
                        "退出当前账号",
                        false,
                        v ->
                                HubStreamUi.hubDialog(this)
                                        .setTitle("退出当前连接账号？")
                                        .setMessage("退出后可登录其他账号；电脑绑定和本地通道设置会保留。")
                                        .setNegativeButton("取消", null)
                                        .setPositiveButton(
                                                "退出并切换",
                                                (dialog, which) -> {
                                                    endBrowserLogin(null);
                                                    authorizationUrl = "";
                                                    network.logout(this::renderNetwork);
                                                })
                                        .show());
        boolean accountRequired = store.transport().transport().usesAccount();
        HubMotion.panelVisible(this, remoteAccount, accountRequired, null);
        updateAccountActions(accountRequired, false, false);
        gap(account, 12);
        account.addView(label("账号内的电脑", 15, TEXT));
        peerList = column();
        account.addView(peerList);
    }

    private void buildSettingsPage(LinearLayout settings) {
        content = settings;
        TextView settingsTitle = label("设置", 24, TEXT);
        settingsTitle.setTypeface(null, Typeface.BOLD);
        settings.addView(settingsTitle);
        gap(settings, 16);
        HubSettingsGroups.appearance(this, this::switchTheme);
        LinearLayout connectionSettings = card("连接");
        settingLink(connectionSettings, "账号与连接", "", v -> openAccount());

        refreshTabletSettings = HubSettingsGroups.tablet(this, store, TEXT,
                orientation -> selectedOrientationIndex = orientation, this::showProgress);
        LinearLayout display = card("远程桌面");
        settingLink(display, "远程桌面画质", "", v -> showQualityPresets());
        final View[] panelMode = {null};
        panelMode[0] =
                settingLink(
                        display,
                        "面板展开方式",
                        HubPanelLayout.label(this),
                        v ->
                                HubPanelLayout.show(
                                        this,
                                        () ->
                                                settingValue(
                                                        panelMode[0], HubPanelLayout.label(this))));
        HubSettingsGroups.audio(this);
        LinearLayout input = card("输入");
        View shortcutsRow = settingLink(input, "系统快捷键", "", v -> showShortcuts());
        shortcutsState =
                (TextView)
                        ((LinearLayout) ((LinearLayout) shortcutsRow).getChildAt(0)).getChildAt(1);
        shortcutsState.setVisibility(View.VISIBLE);
        refreshShortcutsState();
        LinearLayout updateCard = card("版本与更新");
        // Match the visible inset of the vertically centered check row.
        updateCard.setPadding(dp(16), dp(28), dp(16), dp(12));
        updateCard.addView(
                new HubUpdatePanel(this, updates, () -> !busy && activeCoordinator == null),
                new LinearLayout.LayoutParams(-1, -2));
        LinearLayout advanced = card("高级");
        settingLink(advanced, "音视频与输入高级设置", "", v -> showPage(5));
        settingLink(
                advanced,
                "屏幕键盘布局",
                "",
                v -> startActivity(new Intent(this, HubKeyboardLayoutsActivity.class)));
        settingLink(
                advanced,
                "兼容主机",
                "独立管理兼容串流主机与配对",
                v -> startActivity(new Intent(this, HubCompatibleActivity.class)));
        if (new HubLoginSecrets(this).saved() || "legacy".equals(store.hostPolicyMode()))
            settingLink(
                    advanced,
                    "旧版登录设置",
                    "",
                    v ->
                            HubStreamUi.hubDialog(this)
                                    .setTitle("旧版登录设置")
                                    .setView(HubLoginSettings.view(this, false, null))
                                    .setPositiveButton("取消", null)
                                    .show());
        LinearLayout help = card("帮助");
        settingLink(help, "使用手册", "", v -> showManual());
        LinearLayout authorization = card("安全与权限");
        authorization.addView(label("电脑端「设备权限」可撤销短码授权。", 14, MUTED));
        textButton(
                        authorization,
                        "清除当前电脑绑定",
                        DANGER,
                        v ->
                                HubStreamUi.hubDialog(this)
                                        .setTitle("清除电脑绑定？")
                                        .setMessage("将清除本机的绑定、预览和旧版登录密码，之后需要重新配对。要撤销短码授权，请在电脑的「设备权限」中操作。")
                                        .setNegativeButton("取消", null)
                                        .setPositiveButton(
                                                "清除",
                                                (dialog, which) -> {
                                                    if (!canChangeComputer()) return;
                                                    store.clearBinding();
                                                    resetComputerViews();
                                                    showProgress("电脑绑定已清除。");
                                                })
                                        .show()
                                        .getButton(AlertDialog.BUTTON_POSITIVE)
                                        .setTextColor(DANGER));
    }

    private void buildAudioVideoPage(LinearLayout advancedPage) {
        content = advancedPage;
        pageHeader(advancedPage, "音视频与输入", "返回设置");
        new HubAdvancedSettingsView(this, store, TEXT, MUTED, ACCENT_DARK).build();
    }

    private void buildDevicePage(LinearLayout devicePage) {
        content = devicePage;
        pageHeader(devicePage, store.get("deviceName", "设备详情"), "返回全部设备");
        detailsState = label("", 14, MUTED);
        detailsState.setPadding(dp(48), 0, 0, dp(8));
        devicePage.addView(detailsState);
        detailsFeedback = label("", 14, MUTED);
        detailsFeedback.setVisibility(View.GONE);
        detailsFeedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        devicePage.addView(detailsFeedback);
        LinearLayout preview = card("");
        preview.setPadding(dp(16), dp(16), dp(16), dp(16));
        FrameLayout previewArea = new FrameLayout(this);
        GradientDrawable previewSurface =
                new GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM, new int[] {SURFACE, FIELD});
        previewSurface.setCornerRadius(dp(8));
        previewArea.setBackground(previewSurface);
        previewArea.setClipToOutline(true);
        preview.addView(previewArea, new LinearLayout.LayoutParams(-1, dp(220)));
        detailsPreview = new ImageView(this);
        detailsPreview.setScaleType(ImageView.ScaleType.CENTER_CROP);
        detailsPreview.setContentDescription("本机缓存的上次连接预览");
        previewArea.addView(detailsPreview, new FrameLayout.LayoutParams(-1, -1));
        previewCaption = label("暂无预览", 13, MUTED);
        previewCaption.setGravity(Gravity.CENTER);
        previewCaption.setPadding(dp(16), dp(16), dp(16), dp(16));
        previewArea.addView(previewCaption, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout operations = card("连接与操作");
        moduleRow(
                operations,
                moduleCell("远程桌面", "screen", true, v -> startSession("remote", "auto", 0)),
                moduleCell("用作副屏", "windows", false, v -> connectTablet(true)));
        settingLink(operations, "文件与传图", "浏览共享文件夹和传输任务", v -> openFiles());
        settingLink(operations, "连接诊断", "查看最近连接记录并检查连接", v -> showConnectionDiagnostics());
        settingLink(operations, "连接地址", "已绑定电脑的地址信息", v -> showConnectionAddresses());
        settingLink(operations, "设备设置", "方向、画质、输入与声音", v -> showPage(2));
        LinearLayout previews = card("安全与权限");
        previews.addView(label("仅可浏览电脑授权的目录。", 14, TEXT));
        gap(previews, 8);
        previews.addView(label("InPalm 隐私保护：电脑按 Ctrl+Alt+F12 恢复。", 14, MUTED));
        textButton(
                previews,
                "清除上次连接预览",
                DANGER,
                v ->
                        HubStreamUi.hubDialog(this)
                                .setTitle("清除电脑预览？")
                                .setMessage("只清除本机缓存的预览图片；下次连接成功后会重新生成。")
                                .setNegativeButton("取消", null)
                                .setPositiveButton(
                                        "清除",
                                        (d, w) -> {
                                            HubDevicePreview.forget(
                                                    this, store.get("deviceId", ""));
                                            refreshPreview();
                                        })
                                .show());
    }

    private void refreshPreview() {
        if (homePreview == null) return;
        android.graphics.Bitmap image = HubDevicePreview.read(this, store.get("deviceId", ""));
        if (previewCaption != null)
            previewCaption.setVisibility(image == null ? View.VISIBLE : View.GONE);
        if (detailsPreview != null)
            detailsPreview.setVisibility(image == null ? View.INVISIBLE : View.VISIBLE);
        for (ImageView target : new ImageView[] {homePreview, detailsPreview})
            if (target != null) {
                if (image != null) {
                    target.setPadding(0, 0, 0, 0);
                    target.setImageTintList(null);
                    target.setImageBitmap(image);
                    target.setScaleType(ImageView.ScaleType.CENTER_CROP);
                } else {
                    target.setImageResource(R.drawable.ic_hub_computer);
                    target.setImageTintList(
                            android.content.res.ColorStateList.valueOf(ACCENT_DARK));
                    target.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    target.setPadding(dp(16), dp(16), dp(16), dp(16));
                }
            }
    }

    private String actualRoute(String host) {
        List<HubAddressLabels.Link> links = HubAddressLabels.currentLinks();
        try {
            HubTransports.Settings settings = store.transport();
            return HubAddressLabels.actualRoute(
                    host,
                    links,
                    settings.provider,
                    lastNetworkState != null && lastNetworkState.vpnActive,
                    HubRoutes.usableAddresses(settings.manualAddresses));
        } catch (IllegalArgumentException ignored) {
            return HubAddressLabels.describe(host, links);
        }
    }

    private void refreshShortcutsState() {
        if (shortcutsState != null)
            shortcutsState.setText(
                    !HubSystemShortcuts.requested(this)
                            ? "已关闭"
                            : HubSystemShortcuts.authorized(this) ? "已开启" : "待系统授权");
    }

    private void showShortcuts() {
        boolean requested = HubSystemShortcuts.requested(this),
                authorized = HubSystemShortcuts.authorized(this);
        AlertDialog.Builder dialog =
                HubStreamUi.hubDialog(this)
                        .setTitle("系统快捷键")
                        .setMessage(!requested ? "已关闭" : authorized ? "已开启并取得系统授权" : "已开启，等待系统授权")
                        .setNegativeButton("取消", null);
        if (requested)
            dialog.setNeutralButton(
                    "停用快捷键",
                    (d, w) -> {
                        HubSystemShortcuts.request(this, false);
                        refreshShortcutsState();
                    });
        if (!requested || !authorized)
            dialog.setPositiveButton(
                    authorized ? "开启" : "前往系统授权",
                    (d, w) -> {
                        HubSystemShortcuts.request(this, true);
                        refreshShortcutsState();
                        if (!authorized)
                            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    });
        dialog.show();
    }

    private static final String TABLET_TIPS =
            "按屏幕比例匹配中档，首次最高 60 FPS。"
            + "\n\n有黑边：在「协同与画面 → 当前分辨率」选匹配尺寸。"
            + "\n两屏一样：电脑显示设置选「扩展」。"
            + "\n仅壁纸黑：退出动态壁纸软件。"
            + "\n常掉线：试试 USB 网络共享。";

    private void connectTablet(boolean automaticLink) {
        if (store.tabletSize().isEmpty()) {
            AlertDialog.Builder first = HubStreamUi.hubDialog(this)
                    .setTitle("首次使用副屏")
                    .setMessage(TABLET_TIPS);
            if (automaticLink)
                first.setPositiveButton("自动连接", (d, w) -> startSession("tablet", "auto", selectedOrientation()))
                        .setNegativeButton("取消", null);
            else
                first.setPositiveButton("无线网络", (d, w) -> startSession("tablet", "lan", selectedOrientation()))
                        .setNeutralButton("USB 网络共享", (d, w) -> startSession("tablet", "usb", selectedOrientation()));
            first.show();
            return;
        }
        if (automaticLink) {
            startSession("tablet", "auto", selectedOrientation());
            return;
        }
        AlertDialog.Builder routes = HubStreamUi.hubDialog(this)
                .setTitle("副屏连接方式")
                .setItems(new String[]{"无线网络", "USB 网络共享"},
                        (d, which) -> startSession("tablet", which == 0 ? "lan" : "usb", selectedOrientation()));
        if (store.hasTabletOverride()) {
            String revision = store.get("bindingRevision", "");
            routes.setNeutralButton("恢复自动中档", (d, w) -> {
                store.saveTabletSize(revision, "auto");
                connectTablet(false);
            });
        }
        routes.show();
    }

    private void showManual() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout sections = column();
        sections.setPadding(dp(24), dp(8), dp(24), dp(16));
        scroll.addView(sections);
        manualSection(sections, "添加电脑", "两端连接同一网络或使用 USB 网络共享。电脑点「绑定设备」，本机点「添加电脑」→「查找附近电脑」。选中电脑并输入 6 位短码，两端校验码一致才在电脑点「允许绑定」。");
        manualSection(sections, "连接", "同一网络直接连接。外出前，在“账号与连接”中选择两端相同的异地通道并登录。");
        manualSection(sections, "无线副屏", "点「用作副屏」并选择「无线网络」。在「设置 → 副屏」可选 60 或 90 FPS 上限，局域网和异地共用。由电脑发起时，先在这里开启「接收电脑副屏请求」，再在电脑点「连接副屏」。");
        manualSection(sections, "副屏显示", "首次按本机屏幕比例请求中档。要提高清晰度或减少黑边，在「协同与画面 → 当前分辨率」选标有「匹配」的尺寸。可在首页点「用作副屏 → 恢复自动中档」。两屏画面一样时，在 Windows 显示设置里为副屏选择「扩展」。");
        manualSection(sections, "只有背景发黑", "窗口正常显示时，先退出 Wallpaper Engine 等动态壁纸软件，在 Windows「个性化 → 背景」选纯色。恢复后可给每块屏幕单独设置壁纸。");
        manualSection(sections, "副屏断开", "原会话无法恢复时，先在电脑端确认串流已结束，再重新连接。可互访的局域网或 USB 网络共享无需代理。");
        manualSection(sections, "文件与传图", "在电脑的「设备权限」中开启文件访问，选择共享目录。在手机或平板点「文件与传图」，浏览、下载或发送文件和图片。");
        manualSection(
                sections,
                "键盘",
                "Ctrl+Alt+Tab 切换电脑窗口。可选“系统快捷键”需手动授权：Alt+Tab 按住选择、松开确认，Win+Tab 打开任务视图。");
        manualSection(sections, "停止连接", "点电脑顶栏的连接状态，可断开或暂停接受连接。重启后仍保持暂停，可在同一位置恢复。使用 InPalm 隐私保护时，在电脑按 Ctrl+Alt+F12 恢复画面。");
        HubStreamUi.hubDialog(this)
                .setTitle("使用手册")
                .setView(scroll)
                .setPositiveButton("取消", null)
                .show();
        scroll.getLayoutParams().height =
                dp(Math.min(520, Math.max(160, (int) (HubWindowLayout.of(this).heightDp * .6f))));
        scroll.requestLayout();
    }

    private void manualSection(LinearLayout parent, String title, String body) {
        TextView heading = label(title, 18, TEXT);
        heading.setTypeface(null, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-1, -2);
        size.topMargin = dp(16);
        size.bottomMargin = dp(6);
        parent.addView(heading, size);
        parent.addView(label(body, 14, TEXT));
    }

    private int selectedOrientation() {
        int i = selectedOrientationIndex;
        return i == 0 ? deviceOrientation() : (i - 1) * 90;
    }

    private int deviceOrientation() {
        android.view.Display display = getWindowManager().getDefaultDisplay();
        Point point = new Point();
        display.getRealSize(point);
        int rotation = display.getRotation();
        boolean naturalPortrait =
                (rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180)
                        ? point.y > point.x
                        : point.x > point.y;
        return (naturalPortrait ? new int[] {90, 0, 270, 180} : new int[] {0, 90, 180, 270})
                [rotation];
    }

    private interface Work {
        String execute() throws Exception;
    }

    private void checkComputer() {
        if (!store.bound()) {
            showProgress("请先添加电脑。");
            return;
        }
        run(
                "正在检查电脑状态…",
                () -> {
                    HubSessionCoordinator checker =
                            new HubSessionCoordinator(this, this::showProgress);
                    activeCoordinator = checker;
                    try {
                        return checker.checkStatus();
                    } finally {
                        activeCoordinator = null;
                    }
                });
    }

    private void loginAccount() {
        if (busy || loginRequest != null || browserLoginRevision != null) return;
        try {
            if (!store.transport().transport().usesAccount()) {
                showProgress("当前通道无需登录账号。");
                return;
            }
            if (applyProvider.isEnabled()) {
                showProgress("请先保存并应用通道。");
                return;
            }
        } catch (IllegalArgumentException error) {
            showProgress(error.getMessage());
            return;
        }
        java.util.concurrent.atomic.AtomicBoolean request = new java.util.concurrent.atomic.AtomicBoolean();
        loginRequest = request;
        accountFeedback.setVisibility(View.GONE);
        String revision = store.get("transportRevision", "");
        renderLoginActions();
        networkStatus.setText("正在获取账号授权地址…");
        network.login(request::get,
                (state, error) -> {
                    if (isDestroyed() || request != loginRequest || request.get()) return;
                    loginRequest = null;
                    renderLoginActions();
                    if (!revision.equals(store.get("transportRevision", ""))) return;
                    renderNetwork(state, error);
                    if (error != null) return;
                    if (state == null) {
                        networkStatus.setText("未取得账号状态，请重试。");
                        return;
                    }
                    if (state.loggedIn()) {
                        beginBrowserWait();
                        if (foreground) pollBrowserLogin();
                    } else if (!authorizationUrl.isEmpty() && foreground) openAuthorization();
                });
    }

    private void beginBrowserWait() {
        browserLoginRevision = store.get("transportRevision", "");
        loginPollUntil = android.os.SystemClock.elapsedRealtime() + 25000;
        renderLoginActions();
    }

    private boolean liveBrowserLogin() {
        return browserLoginRevision != null && browserLoginRevision.equals(store.get("transportRevision", ""));
    }

    private void renderLoginActions() {
        if (cancelNetworkLoginButton == null) return;
        boolean waiting = loginRequest != null || browserLoginRevision != null;
        cancelNetworkLoginButton.setVisibility(waiting ? View.VISIBLE : View.GONE);
        loginAccountButton.setEnabled(!waiting);
        connectNetworkButton.setEnabled(!waiting);
    }

    private void endBrowserLogin(String message) {
        if (loginRequest != null) loginRequest.set(true);
        if (loginConnectRequest != null) loginConnectRequest.set(true);
        loginRequest = null;
        loginConnectRequest = null;
        browserLoginRevision = null;
        loginVpnConsent = loginTunnelStarting = false;
        loginBrowserOpen = loginReadyNotified = false;
        EmbeddedVpnService.clearLoginReady(this);
        main.removeCallbacks(loginPoll);
        renderLoginActions();
        if (message != null) {
            accountFeedback.setVisibility(View.GONE);
            networkStatus.setText(message);
        }
    }

    private void pollBrowserLogin() {
        if ((!foreground && !loginBrowserOpen) || isFinishing() || browserLoginRevision == null || loginVpnConsent) return;
        if (!liveBrowserLogin()) { endBrowserLogin(null); return; }
        if (android.os.SystemClock.elapsedRealtime() >= loginPollUntil) {
            endBrowserLogin(loginTunnelStarting ? "异地连接超时，请重新连接。" : "等待授权超时。请检查浏览器中的授权结果，再重试登录。");
            return;
        }
        main.removeCallbacks(loginPoll);
        main.postDelayed(loginPoll, 1500);
        if (loginPollInFlight || busy) return;
        loginPollInFlight = true;
        long attemptDeadline = loginPollUntil;
        network.status((state, error) -> {
            loginPollInFlight = false;
            if ((!foreground && !loginBrowserOpen) || isDestroyed() || !liveBrowserLogin() || attemptDeadline != loginPollUntil ||
                    state == null || !state.revision.equals(browserLoginRevision)) return;
            if (!foreground) {
                if (error == null && state.loggedIn() && !"NeedsMachineAuth".equals(state.state) && !loginReadyNotified) {
                    loginReadyNotified = true;
                    EmbeddedVpnService.showLoginReady(this);
                }
                return;
            }
            renderNetwork(state, null);
            if (state.vpnActive && state.loggedIn()) { endBrowserLogin(null); return; }
            if (!state.loggedIn() || "NeedsMachineAuth".equals(state.state) || loginTunnelStarting || loginVpnConsent) return;
            Intent consent = network.prepareVpn();
            if (consent == null) connectAfterBrowserLogin();
            else {
                loginVpnConsent = true;
                main.removeCallbacks(loginPoll);
                try { startActivityForResult(consent, REQUEST_LOGIN_VPN); }
                catch (RuntimeException failure) { endBrowserLogin("无法打开系统 VPN 授权，请手动连接。"); }
            }
        });
    }

    private void connectAfterBrowserLogin() {
        if (!liveBrowserLogin()) return;
        loginTunnelStarting = true;
        loginPollUntil = android.os.SystemClock.elapsedRealtime() + 25000;
        String revision = browserLoginRevision;
        java.util.concurrent.atomic.AtomicBoolean request = new java.util.concurrent.atomic.AtomicBoolean();
        loginConnectRequest = request;
        networkStatus.setText("账号已授权，正在建立异地连接…");
        network.connect(request::get, (state, error) -> {
            if (isDestroyed() || request != loginConnectRequest || !revision.equals(browserLoginRevision)) return;
            loginConnectRequest = null;
            if (error != null) endBrowserLogin(error);
            else if (state != null && state.vpnActive) { endBrowserLogin(null); renderNetwork(state, null); }
        });
        main.removeCallbacks(loginPoll);
        main.postDelayed(loginPoll, 1500);
    }

    private void setBusy(boolean value) {
        HubUpdates.setPreparing(value);
        if (provider != null) {
            provider.setEnabled(!value);
            for (int i = 0; i < provider.getChildCount(); i++)
                provider.getChildAt(i).setEnabled(!value);
            providerServer.setEnabled(!value);
            providerManual.setEnabled(!value);
        }
        busy = value;
        homeActions.setVisibility(busy ? View.GONE : View.VISIBLE);
        connectionInfo.setVisibility(busy ? View.GONE : lastConnectionHint.getVisibility());
        if (value && presenceCoordinator != null) presenceCoordinator.cancel();
        for (Button button : actions)
            if (button != cancelConnection) {
                button.setEnabled(!value);
                button.setAlpha(1f);
            }
        for (View view : modeActions) {
            view.setEnabled(!value);
            view.setAlpha(1f);
        }
        renderDeviceState();
        updateProviderApply();
    }

    private void run(Work work) {
        run("正在处理…", work, null);
    }

    private void run(Work work, Runnable onSuccess) {
        run("正在处理…", work, onSuccess);
    }

    private void run(String progress, Work work) {
        run(progress, work, null);
    }

    private void run(String progress, Work work, Runnable onSuccess) {
        run(progress, work, onSuccess, null);
    }

    private void run(String progress, Work work, Runnable onSuccess, java.util.function.Consumer<String> onFailure) {
        if (busy) return;
        final long operation = ++operationGeneration;
        setBusy(true);
        showProgress(progress);
        worker.execute(
                () -> {
                    String message;
                    boolean success = false;
                    try {
                        message = work.execute();
                        success = true;
                    } catch (java.util.concurrent.CancellationException e) {
                        message = e.getMessage();
                    } catch (Exception e) {
                        message =
                                "未完成："
                                        + (e.getMessage() == null
                                                ? e.getClass().getSimpleName()
                                                : e.getMessage());
                    }
                    final String result = message;
                    final boolean succeeded = success;
                    main.post(
                            () -> {
                                if (isDestroyed() || operation != operationGeneration) return;
                                computerOnline = succeeded && store.bound();
                                presenceValidUntil =
                                        computerOnline
                                                ? android.os.SystemClock.elapsedRealtime() + 15000
                                                : 0;
                                presenceNetwork = HubNetworkStamp.current();
                                lastOperationFailed = !succeeded;
                                nextPresenceAt = android.os.SystemClock.elapsedRealtime() + 12000;
                                setBusy(false);
                                computerName.setText(store.get("deviceName", "我的电脑"));
                                refreshBindingSummary();
                                refreshDiagnosticsCard();
                                if (!hosts.hasFocus()) hosts.setText(bindingAddresses());
                                if (succeeded && onSuccess != null) onSuccess.run();
                                if (!succeeded && onFailure != null) onFailure.accept(result);
                                showProgress(result);
                            });
                });
    }

    private void refreshComputerPresence() {
        if (Game.isHubConnectionStopping()) {
            // Do not cache the host's pre-disconnect snapshot for another 12 seconds.
            nextPresenceAt = 0;
            renderDeviceState();
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        String networkKey = HubNetworkStamp.current();
        if (!networkKey.equals(presenceNetwork)) {
            presenceNetwork = networkKey;
            presenceValidUntil = nextPresenceAt = 0;
            if (presenceCoordinator != null) presenceCoordinator.cancel();
        }
        if (now >= presenceValidUntil) {
            computerOnline = false;
            mediaState = "";
            presenceHost = "";
            renderDeviceState();
        }
        if (busy || presenceChecking || !store.bound() || now < nextPresenceAt) return;
        presenceChecking = true;
        nextPresenceAt = now + 12000;
        if (!computerOnline) renderDeviceState();
        final String revision = store.get("bindingRevision", "");
        HubSessionCoordinator checker = presenceProbe.create(this);
        presenceCoordinator = checker;
        presenceProbe.check(
                checker,
                main,
                checked -> {
                    presenceChecking = false;
                    if (presenceCoordinator == checker) presenceCoordinator = null;
                    if (isDestroyed()
                            || !foreground
                            || busy
                            || checker.isCancelled()
                            || !networkKey.equals(presenceNetwork)
                            || !revision.equals(store.get("bindingRevision", ""))) return;
                    computerOnline = checked != null;
                    presenceHost = checked == null ? "" : checker.selectedHost();
                    presenceValidUntil =
                            checked == null ? 0 : android.os.SystemClock.elapsedRealtime() + 15000;
                    mediaState = "";
                    if (checked != null) {
                        lastOperationFailed = false;
                        JSONObject remote = checked.optJSONObject("remote"),
                                tablet = checked.optJSONObject("tablet");
                        if ((remote != null && remote.optBoolean("streaming"))
                                || (tablet != null && tablet.optBoolean("streaming")))
                            mediaState = " · 正在串流";
                        else if (remote != null && remote.optBoolean("backendReleasePending"))
                            mediaState = " · 正在结束连接";
                        else if (remote != null && remote.optBoolean("backendBusy"))
                            mediaState = " · 串流引擎占用中";
                        else if (tablet != null && tablet.optBoolean("desktopCleanupPending"))
                            mediaState =
                                    tablet.optBoolean("tabletDisplayCloned")
                                            ? " · 请在电脑显示设置中断开复制的虚拟屏"
                                            : " · 正在回收副屏";
                    }
                    renderDeviceState();
                });
    }

    private void showProgress(String message) {
        main.post(
                () -> {
                    if (isDestroyed()) return;
                    TextView target =
                            currentPage == 1
                                    ? bindingFeedback
                                    : currentPage == 4 ? accountFeedback
                                    : currentPage == 6 ? detailsFeedback : status;
                    if (target == null) return;
                    target.setText(message == null ? "操作未完成，请重试。" : message);
                    target.setVisibility(View.VISIBLE);
                    if (currentPage == 1 || currentPage == 4 || currentPage == 6)
                        target.post(
                                () ->
                                        target.requestRectangleOnScreen(
                                                new Rect(
                                                        0,
                                                        0,
                                                        target.getWidth(),
                                                        target.getHeight()),
                                                true));
                });
    }

    private void refreshDiagnosticsCard() {
        if (lastConnectionSummary == null) return;
        connectionInfo.setVisibility(!busy && store.bound() ? View.VISIBLE : View.GONE);
        JSONObject record;
        try {
            record = new JSONObject(store.get("sessionDiagnostics", "{}"));
        } catch (org.json.JSONException ignored) {
            record = new JSONObject();
        }
        long started = store.bound() ? record.optLong("startedAt", 0) : 0;
        String hint = started > 0 ? HubConnectionFeedback.sessionHint(record) : null;
        lastConnectionHint.setText(hint);
        lastConnectionHint.setVisibility(hint == null ? View.GONE : View.VISIBLE);
        connectionInfo.setVisibility(busy ? View.GONE : lastConnectionHint.getVisibility());
        failureDetails.setVisibility(lastConnectionHint.getVisibility());
        lastConnectionSummary.setVisibility(lastConnectionHint.getVisibility());
        if (hint == null) {
            lastConnectionSummary.setText("");
            return;
        }
        JSONObject phases = record.optJSONObject("phases");
        long first = phases == null ? -1 : phases.optLong("first-frame", -1);
        String mode = "tablet".equals(record.optString("mode")) ? "副屏" : "远程桌面";
        lastConnectionSummary.setText("上次" + mode + (first >= 0 ? "中断" : "未完成"));
    }

    private void showConnectionDiagnostics() {
        LinearLayout panel = column();
        TextView result = label("", 14, TEXT);
        result.setPadding(dp(24), dp(8), dp(24), dp(8));
        result.setVisibility(View.GONE);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        View divider = new View(this);
        divider.setBackgroundColor(BORDER);
        panel.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        panel.addView(HubStreamUi.diagnosticsView(this, null));
        panel.addView(result);
        AlertDialog dialog =
                HubStreamUi.hubDialog(this)
                        .setTitle("最近一次连接")
                        .setView(panel)
                        .setPositiveButton("取消", null)
                        .setNeutralButton("检查连接", null)
                        .setNegativeButton(
                                "复制诊断",
                                (d, w) ->
                                        ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                                                .setPrimaryClip(
                                                        ClipData.newPlainText(
                                                                "InPalm连接诊断",
                                                                HubSessionDiagnostics.export(
                                                                        this))))
                        .create();
        dialog.setOnShowListener(
                d ->
                        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
                                .setOnClickListener(
                                        v -> {
                                            Button check =
                                                    dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
                                            result.setVisibility(View.VISIBLE);
                                            if (!store.bound()) {
                                                result.setText("请先点「添加电脑」→「查找附近电脑」完成绑定。");
                                                return;
                                            }
                                            check.setEnabled(false);
                                            result.setText("正在检查…");
                                            worker.execute(
                                                    () -> {
                                                        String message;
                                                        try {
                                                            message =
                                                                    new HubSessionCoordinator(
                                                                                    this,
                                                                                    ignored -> {})
                                                                            .checkStatus();
                                                        } catch (Exception error) {
                                                            message = "检查未完成：" + error.getMessage();
                                                        }
                                                        final String feedback = message;
                                                        main.post(
                                                                () -> {
                                                                    if (dialog.isShowing()) {
                                                                        result.setText(feedback);
                                                                        check.setEnabled(true);
                                                                    }
                                                                });
                                                    });
                                        }));
        dialog.show();
    }

    private String bindingAddresses() {
        try {
            HubTransports.Settings settings = store.transport();
            return "manual".equals(settings.provider)
                    ? settings.manualAddresses
                    : store.get("hosts", "");
        } catch (IllegalArgumentException error) {
            return "";
        }
    }

    private void showConnectionAddresses() {
        List<String> annotated = new ArrayList<>();
        List<HubAddressLabels.Link> links = HubAddressLabels.currentLinks();
        String current = computerOnline ? presenceHost : "";
        for (String address : HubRoutes.usableAddresses(bindingAddresses()))
            annotated.add(HubAddressLabels.line(address, current, links));
        String addresses = android.text.TextUtils.join("\n\n", annotated);
        String detail = addresses.isEmpty() ? "尚未发现可用的 IPv4 地址" : addresses;
        if (store.bound()) detail += "\n\n已绑定，可检查电脑状态或开始连接。";
        AlertDialog.Builder dialog = HubStreamUi.hubDialog(this)
                .setTitle("连接地址")
                .setMessage(detail)
                .setPositiveButton("取消", null);
        if (store.bound())
            dialog.setNeutralButton("更新地址", (d, w) -> showAddressUpdate());
        dialog.show();
    }

    private void showAddressUpdate() {
        if (busy || !store.bound()) return;
        LinearLayout panel = column();
        panel.setPadding(dp(24), dp(8), dp(24), dp(8));
        EditText address = field(panel, "电脑 IPv4 地址", "输入电脑当前显示的 IPv4", false);
        address.setInputType(InputType.TYPE_CLASS_TEXT);
        address.setSingleLine(true);
        address.setText(store.get("lastHost", ""));
        AlertDialog dialog = HubStreamUi.hubDialog(this)
                .setTitle("更新电脑地址")
                .setView(panel)
                .setNegativeButton("取消", null)
                .setPositiveButton("验证并保存", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String host = address.getText().toString().trim();
                    if (!HubRoutes.isUsableIpv4(host)) {
                        address.setError("请输入 IPv4 地址，不含端口或网址。");
                        return;
                    }
                    if (busy) return;
                    HubSessionCoordinator checker = new HubSessionCoordinator(this, this::showProgress);
                    dialog.dismiss();
                    run("正在验证电脑地址…", () -> {
                        activeCoordinator = checker;
                        try {
                            checker.updateAddress(host);
                            return "电脑地址已更新，原绑定保留。";
                        } finally {
                            activeCoordinator = null;
                        }
                    }, () -> {
                        presenceHost = checker.selectedHost();
                        renderDeviceState();
                    });
                }));
        dialog.show();
    }

    private void renderDeviceState() {
        if (deviceState == null || deviceStateDot == null) return;
        int color =
                busy ? WARNING : lastOperationFailed ? DANGER : computerOnline ? SUCCESS : MUTED;
        boolean bound = store.bound();
        String presence = computerOnline ? "在线" : presenceChecking || nextPresenceAt == 0
                ? "正在检查连接" : "暂不可达";
        String route = computerOnline && !presenceHost.isEmpty() ? " · " + actualRoute(presenceHost) : "";
        if (detailsState != null) {
            String address = route.isEmpty() ? "" : route + " · " + presenceHost;
            detailsState.setText(bound ? presence + address : "尚未绑定电脑");
        }
        if (busy) deviceState.setText("正在连接");
        else if (Game.isHubConnectionStopping()) deviceState.setText("正在结束连接");
        else if (lastOperationFailed) deviceState.setText("连接未完成");
        else if (computerOnline) deviceState.setText("在线" + route + mediaState);
        else deviceState.setText(bound ? presence : "未绑定");
        deviceState.setTextColor(busy || lastOperationFailed ? color : MUTED);
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(color);
        deviceStateDot.setBackground(dot);
    }

    private void finishBindingInput() {
        hosts.clearFocus();
        invitation.clearFocus();
        pageRoot.requestFocus();
        ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                .hideSoftInputFromWindow(pageRoot.getWindowToken(), 0);
    }

    private void buildProviderCard() {
        LinearLayout card = card("连接方式");
        providerSaved = label("正在读取通道设置…", 14, MUTED);
        card.addView(providerSaved);
        gap(card, 12);

        provider = new RadioGroup(this);
        provider.setOrientation(RadioGroup.VERTICAL);
        provider.setContentDescription("连接通道");
        String[] descriptions = {
            "异地连接，使用 Tailscale 账号", "异地连接，使用自己的 Headscale 服务", "同一网络或 USB 共享，无需账号", "指定电脑地址，无需账号"
        };
        for (int i = 0; i < HubTransports.IDS.length; i++) {
            RadioButton choice = new RadioButton(this);
            choice.setId(View.generateViewId());
            choice.setText(
                    getString(
                            R.string.streamhub_transport_choice,
                            HubTransports.LABELS[i],
                            descriptions[i]));
            choice.setTextColor(TEXT);
            choice.setTextSize(15);
            choice.setButtonTintList(android.content.res.ColorStateList.valueOf(ACCENT_DARK));
            choice.setMinHeight(dp(72));
            choice.setPadding(dp(12), dp(8), dp(12), dp(8));
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(FIELD);
            shape.setCornerRadius(dp(8));
            shape.setStroke(dp(1), BORDER);
            choice.setBackground(
                    new RippleDrawable(
                            android.content.res.ColorStateList.valueOf(RIPPLE), shape, null));
            RadioGroup.LayoutParams size = new RadioGroup.LayoutParams(-1, -2);
            size.bottomMargin = dp(8);
            provider.addView(choice, size);
        }
        provider.check(provider.getChildAt(0).getId());
        card.addView(provider);
        gap(card, 12);
        providerServerPanel = column();
        card.addView(providerServerPanel);
        providerServer =
                field(providerServerPanel, "服务区 HTTPS 地址", "https://vpn.example.com", false);
        providerServer.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        providerServerPanel.addView(label("兼容 Headscale；两端须使用同一服务区。", 14, MUTED));
        providerManualPanel = column();
        card.addView(providerManualPanel);
        providerManual = field(providerManualPanel, "电脑 IPv4 地址", "最多 8 个，用逗号或换行分隔", false);
        providerManualPanel.addView(label("仅使用填写的地址，不自动启用 VPN。首次使用仍需电脑绑定码。", 14, MUTED));
        providerMessage = label("更换服务区前请先退出账号。", 14, MUTED);
        card.addView(providerMessage);
        try {
            HubTransports.Settings settings = store.transport();
            hosts.setEnabled(true);
            for (int i = 0; i < HubTransports.IDS.length; i++)
                if (HubTransports.IDS[i].equals(settings.provider))
                    provider.check(provider.getChildAt(i).getId());
            providerServer.setText(settings.serverUrl);
            providerManual.setText(settings.manualAddresses);
            providerSaved.setText("已应用：" + settings.transport().label());
        } catch (IllegalArgumentException error) {
            providerSaved.setText(error.getMessage());
        }
        provider.setOnCheckedChangeListener(
                (group, checkedId) -> {
                    if (renderingProvider || providerChoicePending) return;
                    // Coalesce RadioGroup broadcasts before restoring or applying the selection.
                    providerChoicePending = true;
                    main.post(
                            () -> {
                                providerChoicePending = false;
                                if (!isDestroyed()) providerChoiceChanged();
                            });
                });
        showProviderFields();
        applyProvider = button(card, "保存地址", false, v -> saveProvider());
        android.text.TextWatcher changes =
                new android.text.TextWatcher() {
                    public void beforeTextChanged(
                            CharSequence s, int start, int count, int after) {}

                    public void onTextChanged(CharSequence s, int start, int before, int count) {
                        updateProviderApply();
                    }

                    public void afterTextChanged(android.text.Editable value) {}
                };
        providerServer.addTextChangedListener(changes);
        providerManual.addTextChangedListener(changes);
        updateProviderApply();
    }

    private int selectedProviderIndex() {
        for (int i = 0; i < provider.getChildCount(); i++)
            if (provider.getChildAt(i).getId() == provider.getCheckedRadioButtonId()) return i;
        return 0;
    }

    private void restoreProviderSelection() {
        try {
            HubTransports.Settings saved = store.transport();
            renderingProvider = true;
            for (int i = 0; i < HubTransports.IDS.length; i++)
                if (saved.provider.equals(HubTransports.IDS[i]))
                    provider.check(provider.getChildAt(i).getId());
        } finally {
            renderingProvider = false;
        }
        showProviderFields();
    }

    private void providerChoiceChanged() {
        if (renderingProvider) return;
        String requested = HubTransports.IDS[selectedProviderIndex()];
        restoreProviderSelection();
        if (busy || requested.equals(store.transport().provider)) return;
        if ("self-hosted".equals(requested) || "manual".equals(requested)) {
            LinearLayout input = column();
            input.setPadding(dp(24), dp(8), dp(24), dp(8));
            boolean server = "self-hosted".equals(requested);
            EditText address =
                    field(
                            input,
                            server ? "服务区 HTTPS 地址" : "电脑 IPv4 地址",
                            server ? "https://vpn.example.com" : "用逗号分隔多个地址",
                            false);
            address.setInputType(
                    InputType.TYPE_CLASS_TEXT | (server ? InputType.TYPE_TEXT_VARIATION_URI : 0));
            address.setText(server ? providerServer.getText() : providerManual.getText());
            AlertDialog dialog =
                    HubStreamUi.hubDialog(this)
                            .setTitle(server ? "配置自建通道" : "配置手动通道")
                            .setView(input)
                            .setNegativeButton("取消", null)
                            .setPositiveButton("保存", null)
                            .create();
            dialog.setOnShowListener(
                    d ->
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                                    .setOnClickListener(
                                            v -> {
                                                try {
                                                    HubTransports.Settings next =
                                                            new HubTransports.Settings(
                                                                    requested,
                                                                    server
                                                                            ? address.getText()
                                                                                    .toString()
                                                                                    .trim()
                                                                            : "",
                                                                    server
                                                                            ? ""
                                                                            : address.getText()
                                                                                    .toString()
                                                                                    .trim());
                                                    dialog.dismiss();
                                                    confirmProvider(next);
                                                } catch (IllegalArgumentException error) {
                                                    address.setError(error.getMessage());
                                                }
                                            }));
            dialog.show();
        } else confirmProvider(new HubTransports.Settings(requested, "", ""));
    }

    private void confirmProvider(HubTransports.Settings settings) {
        if (lastNetworkState != null && lastNetworkState.vpnActive) {
            HubStreamUi.hubDialog(this)
                    .setTitle("切换连接通道？")
                    .setMessage("当前异地连接将断开，电脑绑定和账号保留。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("切换", (d, w) -> applyProviderSettings(settings))
                    .show();
        } else applyProviderSettings(settings);
    }

    private void showProviderFields() {
        String id = HubTransports.IDS[selectedProviderIndex()];
        providerServerPanel.setVisibility("self-hosted".equals(id) ? View.VISIBLE : View.GONE);
        providerManualPanel.setVisibility("manual".equals(id) ? View.VISIBLE : View.GONE);
        updateProviderApply();
    }

    private void refreshBindingSummary() {
        if (bindingSummary == null) return;
        bindingSummary.setText(store.bound() ? "已绑定 · " + store.get("deviceName", "我的电脑") : "");
        bindingSummary.setVisibility(store.bound() ? View.VISIBLE : View.GONE);
        manualButton.setText(fullBindingOpen ? "返回附近发现" : "手动方式");
        nearbyButton.setVisibility(fullBindingOpen ? View.GONE : View.VISIBLE);
        manualAddress.setVisibility(fullBindingOpen ? View.VISIBLE : View.GONE);
        ((View) bindingForm.getParent()).setVisibility(fullBindingOpen ? View.VISIBLE : View.GONE);
    }

    private void updateProviderApply() {
        if (applyProvider == null) return;
        String id = HubTransports.IDS[selectedProviderIndex()];
        applyProvider.setVisibility(
                "manual".equals(id) || "self-hosted".equals(id) ? View.VISIBLE : View.GONE);
        applyProvider.setText("self-hosted".equals(id) ? "保存服务区地址" : "保存电脑地址");
        boolean changed = true;
        try {
            HubTransports.Settings current = store.transport();
            HubTransports.Settings selected =
                    new HubTransports.Settings(
                            HubTransports.IDS[selectedProviderIndex()],
                            providerServer.getText().toString().trim(),
                            providerManual.getText().toString().trim());
            changed =
                    !current.provider.equals(selected.provider)
                            || !current.serverUrl.equals(selected.serverUrl)
                            || !current.manualAddresses.equals(selected.manualAddresses);
        } catch (IllegalArgumentException ignored) {
        }
        applyProvider.setEnabled(!busy && changed);
        applyProvider.setAlpha(1f);
    }


    private void showQualityPresets() {
        HubQualitySettings.show(this, false, () -> showPage(5));
    }

    private void saveProvider() {
        final HubTransports.Settings settings;
        try {
            settings =
                    new HubTransports.Settings(
                            HubTransports.IDS[selectedProviderIndex()],
                            providerServer.getText().toString().trim(),
                            providerManual.getText().toString().trim());
        } catch (IllegalArgumentException error) {
            providerMessage.setText(error.getMessage());
            return;
        }
        confirmProvider(settings);
    }

    private void applyProviderSettings(HubTransports.Settings settings) {
        if (busy || HubFileService.busy() || HubSessionLease.active()) {
            providerMessage.setText("请先结束串流和文件传输，再切换通道。");
            restoreProviderSelection();
            return;
        }
        endBrowserLogin(null);
        if (presenceCoordinator != null) presenceCoordinator.cancel();
        authorizationUrl = "";
        setBusy(true);
        providerMessage.setText("正在应用通道设置…");
        network.configure(
                settings,
                (state, error) -> {
                    if (isDestroyed()) return;
                    setBusy(false);
                    authorizationUrl = "";
                    restoreProviderSelection();
                    if (error != null) {
                        providerMessage.setText(error);
                        renderNetwork(null, error);
                        return;
                    }
                    providerServer.setText(settings.serverUrl);
                    providerManual.setText(settings.manualAddresses);
                    providerSaved.setText("已应用：" + settings.transport().label());
                    providerMessage.setText("已保存。异地连接已暂停，账号与电脑绑定保留。");
                    updateProviderApply();
                    hosts.setText(bindingAddresses());
                    hosts.setEnabled(true);
                    presenceValidUntil = nextPresenceAt = 0;
                    computerOnline = false;
                    renderDeviceState();
                    renderNetwork(state, null);
                    refreshComputerPresence();
                });
    }

    private void buildAddressBinding() {
        LinearLayout binding = card("");
        binding.setPadding(dp(16), dp(16), dp(16), dp(16));
        binding.addView(label("连接同一网络或使用 USB 网络共享", 14, MUTED));
        gap(binding, 8);
        LinearLayout methods = new HubWindowLayout.ActionRow(this, 120, 8);
        binding.addView(methods, -1, -2);
        nearbyButton = button(methods, "查找附近电脑", false, v -> {
            nearbyDialog = HubNearbyPicker.show(this, new HubLanDiscovery(this), this::selectNearby,
                    dismissed -> {
                        if (nearbyDialog == dismissed) nearbyDialog = null;
                    });
        });
        nearbyButton.setPadding(dp(8), dp(8), dp(8), dp(8));
        manualButton = textButton(methods, "手动方式", ACCENT_DARK, v -> {
            fullBindingOpen = !fullBindingOpen;
            bindingAddressInput.setText("");
            bindingAddressInput.setError(null);
            bindingCodeInput.setText("");
            bindingCodeInput.setError(null);
            bindingFeedback.setVisibility(View.GONE);
            nearbyButton.setText("查找附近电脑");
            refreshBindingSummary();
        });
        manualButton.setGravity(Gravity.CENTER);
        manualAddress = column();
        binding.addView(manualAddress);
        bindingAddressInput = field(manualAddress, "电脑 IPv4", "例如 192.168.1.10", false);
        bindingAddressInput.setInputType(InputType.TYPE_CLASS_PHONE);
        bindingAddressInput.setSingleLine(true);
        bindingAddressInput.setContentDescription("电脑 IPv4");
        bindingCodeInput = HubShortCodeForm.style(field(binding, "6 位短码", "例如 012345", false));
        bindingCodeInput.setSelectAllOnFocus(true);
        button(binding, "核对校验码", true, v -> submitAddressBinding());
        gap(binding, 16);
        binding.addView(label("短码见电脑端「绑定设备」。如有网络访问提醒，请先检查。", 14, MUTED));
        bindingSummary = label("", 13, MUTED);
        bindingSummary.setPadding(0, dp(8), 0, 0);
        binding.addView(bindingSummary);
    }

    private void selectNearby(HubLanDiscovery.Device device) {
        if (!device.address.contentEquals(bindingAddressInput.getText())) bindingCodeInput.setText("");
        bindingAddressInput.setText(device.address);
        nearbyButton.setText("已选：" + device.name + " · 更换");
        bindingFeedback.setVisibility(View.GONE);
        bindingCodeInput.requestFocus();
    }

    private void submitAddressBinding() {
        if (!canChangeComputer()) return;
        if (!fullBindingOpen && bindingAddressInput.length() == 0) {
            showProgress("请先点「查找附近电脑」，选择要绑定的电脑。");
            nearbyButton.requestFocus();
            return;
        }
        HubShortCodeForm.Input input = HubShortCodeForm.read(bindingAddressInput, bindingCodeInput);
        if (input == null) return;
        finishBindingInput();
        beginLocalBinding(input.address, input.code);
    }

    private void beginLocalBinding(String address, String code) {
        final boolean nearby = !fullBindingOpen;
        cancelLocalBinding.set(false);
        LinearLayout confirmation = column();
        confirmation.setPadding(dp(24), dp(8), dp(24), dp(8));
        TextView comparisonView = label("", 28, TEXT);
        comparisonView.setVisibility(View.GONE);
        comparisonView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        comparisonView.setGravity(Gravity.CENTER);
        comparisonView.setLetterSpacing(0.12f);
        comparisonView.setPadding(0, dp(16), 0, dp(16));
        confirmation.addView(comparisonView, new LinearLayout.LayoutParams(-1, -2));
        TextView confirmationHint = label("正在连接电脑…", 14, MUTED);
        confirmationHint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        confirmation.addView(confirmationHint);
        ScrollView details = new ScrollView(this);
        details.addView(confirmation);
        AlertDialog waiting =
                HubStreamUi.hubDialog(this)
                        .setTitle("添加电脑")
                        .setView(details)
                        .setNegativeButton(
                                "取消",
                                (dialog, which) -> {
                                    cancelLocalBinding.set(true);
                                    if (localBinding != null) localBinding.cancel();
                                    if (activeCoordinator != null) activeCoordinator.cancel();
                                })
                        .create();
        waiting.setCanceledOnTouchOutside(false);
        waiting.setOnCancelListener(
                dialog -> {
                    cancelLocalBinding.set(true);
                    if (localBinding != null) localBinding.cancel();
                    if (activeCoordinator != null) activeCoordinator.cancel();
                });
        bindingDialog = waiting;
        waiting.setOnDismissListener(dialog -> {
            if (bindingDialog == waiting) bindingDialog = null;
        });
        waiting.show();
        HubShortCodeForm.sizeDialog(this, waiting, windowBounds().width());
        run("正在连接电脑…",
                () -> {
                    HubLocalBinding client = null;
                    HubLocalBinding.Step step = nearby ? HubLocalBinding.Step.NEARBY : HubLocalBinding.Step.MANUAL;
                    try {
                        if (cancelLocalBinding.get())
                            throw new java.util.concurrent.CancellationException("绑定已取消。");
                        final HubLanDiscovery.Device device = HubLocalBinding.lookup(address);
                        client = new HubLocalBinding(device);
                        localBinding = client;
                        if (cancelLocalBinding.get())
                            throw new java.util.concurrent.CancellationException("绑定已取消。");
                        String name = Build.MODEL == null ? "Android 平板" : Build.MODEL;
                        main.post(() -> {
                            if (waiting.isShowing()) confirmationHint.setText("正在核对短码…");
                        });
                        JSONObject request =
                                client.begin(
                                        code,
                                        store.clientId(),
                                        name.length() > 64 ? name.substring(0, 64) : name);
                        String requestId = request.getString("requestId"),
                                comparison = request.getString("comparison");
                        main.post(
                                () -> {
                                    if (waiting.isShowing()) {
                                        waiting.setTitle("等待电脑确认");
                                        comparisonView.setVisibility(View.VISIBLE);
                                        comparisonView.setText(comparison);
                                        comparisonView.setContentDescription("设备校验码：" + comparison);
                                        confirmationHint.setText("请在 90 秒内核对两端校验码，一致才在电脑点「允许绑定」。");
                                    }
                                });
                        step = HubLocalBinding.Step.CONFIRMING;
                        long deadline = android.os.SystemClock.elapsedRealtime() + 90000;
                        while (android.os.SystemClock.elapsedRealtime() < deadline
                                && !cancelLocalBinding.get()) {
                            Thread.sleep(1500);
                            JSONObject result = client.poll(requestId);
                            String state = result.optString("state");
                            if ("approved".equals(state)) {
                                step = HubLocalBinding.Step.APPROVED;
                                String trust = client.verifiedInvitation(result);
                                if (cancelLocalBinding.get())
                                    throw new java.util.concurrent.CancellationException("绑定已取消。");
                                main.post(() -> {
                                    if (!waiting.isShowing()) return;
                                    waiting.setTitle("电脑已确认");
                                    comparisonView.setVisibility(View.GONE);
                                    confirmationHint.setText("正在验证电脑身份…");
                                });
                                JSONObject info =
                                        new HubControlClient(device.address, trust).probeInfo();
                                if (!device.id.equalsIgnoreCase(info.optString("deviceId")))
                                    throw new java.io.IOException("发现的设备与确认身份不一致，原绑定已保留。");
                                HubSessionCoordinator binder =
                                        new HubSessionCoordinator(this, this::showProgress);
                                activeCoordinator = binder;
                                try {
                                    binder.bind(device.address, trust, this::confirmBindingReplacement);
                                } finally {
                                    activeCoordinator = null;
                                }
                                return "已绑定 " + device.name + "。";
                            }
                            if (!"pending".equals(state))
                                throw new java.io.IOException(HubConnectionFeedback.confirmationFailure(state));
                        }
                        throw new java.util.concurrent.CancellationException(cancelLocalBinding.get()
                                ? "绑定已取消，原绑定已保留。"
                                : HubConnectionFeedback.CONFIRMATION_TIMEOUT);
                    } catch (java.io.IOException error) {
                        if (cancelLocalBinding.get())
                            throw new java.util.concurrent.CancellationException("绑定已取消，原绑定已保留。");
                        throw HubLocalBinding.connectionError(error, step);
                    } finally {
                        if (client != null) client.cancel();
                        if (localBinding == client) localBinding = null;
                    }
                },
                () -> {
                    waiting.dismiss();
                    returnHomeAfterBinding();
                },
                failure -> {
                    if (!waiting.isShowing() || cancelLocalBinding.get()) return;
                    waiting.setTitle("绑定未完成");
                    comparisonView.setVisibility(View.GONE);
                    comparisonView.setText("");
                    comparisonView.setContentDescription(null);
                    confirmationHint.setText(failure.startsWith("未完成：") ? failure.substring("未完成：".length()) : failure);
                    waiting.setOnCancelListener(null);
                    Button back = waiting.getButton(AlertDialog.BUTTON_NEGATIVE);
                    back.setText("返回检查");
                    back.setOnClickListener(v -> waiting.dismiss());
                });
    }

    private void returnHomeAfterBinding() {
        invitation.setText("");
        bindingCodeInput.setText("");
        fullBindingOpen = false;
        resetComputerViews();
    }

    private boolean confirmBindingReplacement(String name) throws Exception {
        CountDownLatch answered = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean approved = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicReference<AlertDialog> shown = new AtomicReference<>();
        main.post(() -> {
            if (isDestroyed() || isFinishing()) { answered.countDown(); return; }
            AlertDialog dialog = HubStreamUi.hubDialog(this)
                    .setTitle("替换电脑绑定？")
                    .setMessage("继续将替换当前绑定的 " + name + "，" + name + " 的凭据会被清除。")
                    .setNegativeButton("取消", (d, which) -> answered.countDown())
                    .setPositiveButton("确认替换", (d, which) -> {
                        approved.set(true);
                        answered.countDown();
                    }).create();
            dialog.setOnCancelListener(d -> answered.countDown());
            shown.set(dialog);
            dialog.show();
        });
        try {
            long deadline = android.os.SystemClock.elapsedRealtime() + 60000;
            while (!answered.await(200, TimeUnit.MILLISECONDS)) {
                if (isDestroyed() || isFinishing() || cancelLocalBinding.get()
                        || (activeCoordinator != null && activeCoordinator.isCancelled())
                        || android.os.SystemClock.elapsedRealtime() >= deadline) return false;
            }
            return approved.get();
        } finally {
            main.post(() -> { if (shown.get() != null) shown.get().dismiss(); });
        }
    }

    private void bindComputer() {
        if (!canChangeComputer()) return;
        cancelLocalBinding.set(false);
        String address = hosts.getText().toString().trim(),
                code = invitation.getText().toString().trim();
        try {
            if ("manual".equals(store.transport().provider))
                address = store.transport().manualAddresses;
        } catch (IllegalArgumentException error) {
            showProgress(error.getMessage());
            return;
        }
        final String bindingAddress = address;
        if (address.isEmpty() || (code.isEmpty() && !store.bound())) {
            showProgress("请填写电脑地址和绑定码。");
            return;
        }
        finishBindingInput();
        run(
                () -> {
                    HubSessionCoordinator binder =
                            new HubSessionCoordinator(this, this::showProgress);
                    activeCoordinator = binder;
                    try {
                        binder.bind(bindingAddress, code, this::confirmBindingReplacement);
                    } finally {
                        activeCoordinator = null;
                    }
                    return "绑定已保存。";
                },
                this::returnHomeAfterBinding);
    }

    private void startSession(String mode, String link, int degrees) {
        startSession(mode, link, null, degrees, "", 0, 0, 0, selectedOrientationIndex == 0);
    }

    private void startSession(
            String mode,
            String link,
            HubSessionLease.Reconnect reconnect,
            int degrees,
            String pcRequestId,
            int targetWidth,
            int targetHeight,
            int targetFps,
            boolean requestedAutomatic) {
        if (isDestroyed() || isFinishing() || busy || !store.bound()) {
            if (reconnect != null) new Thread(reconnect::abandon, "Hub-AbandonedSwitch").start();
            if (isDestroyed() || isFinishing()) return;
            if (busy) showProgress("正在处理当前连接，请稍候。");
            else {
                showPage(1);
                showProgress("请先添加电脑。");
            }
            return;
        }
        showPage(0);
        finishBindingInput();
        final String route = link == null ? "auto" : link;
        final boolean automatic = requestedAutomatic;
        final boolean recovering = reconnect != null && reconnect.recovering();
        String progress = recovering ? "串流中断，正在尝试恢复（1/1）…"
                : reconnect != null ? "正在调整画面并自动重连…" : "正在检查已绑定的电脑…";
        run(progress,
                () -> {
                    final long operation = operationGeneration;
                    HubSessionCoordinator coordinator =
                            new HubSessionCoordinator(
                                    this,
                                    message ->
                                            main.post(
                                                    () -> {
                                                        if (!isDestroyed()
                                                                && operation == operationGeneration)
                                                            status.setText(message);
                                                    }),
                                    this::enableTailnetFallback);
                    activeCoordinator = coordinator;
                    main.post(
                            () -> {
                                cancelConnection.setVisibility(View.VISIBLE);
                                cancelConnection.setEnabled(true);
                            });
                    try {
                        Intent session =
                                coordinator.prepare(
                                        mode,
                                        degrees,
                                        route,
                                        automatic,
                                        pcRequestId,
                                        reconnect,
                                        targetWidth,
                                        targetHeight,
                                        targetFps);
                        main.post(
                                () -> {
                                    if (!isDestroyed()
                                            && !isFinishing()
                                            && (!recovering || foreground)
                                            && !coordinator.isCancelled()) {
                                        store.put("sessionWasLaunched", "true");
                                        startActivity(session);
                                        if (reconnect != null) reconnect.delivered();
                                    } else if (reconnect != null) {
                                        new Thread(reconnect::abandon, "Hub-AbandonedSwitch").start();
                                    } else
                                        new Thread(
                                                        () -> {
                                                            HubSessionLease lease =
                                                                    HubSessionLease.start(
                                                                            this, session);
                                                            if (lease != null) lease.end();
                                                        },
                                                        "Hub-AbandonedSession")
                                                .start();
                                });
                        return "正在连接；串流中可点顶部“控制”。";
                    } finally {
                        activeCoordinator = null;
                        main.post(() -> cancelConnection.setVisibility(View.GONE));
                    }
                });
    }

    private void dismissPcRequest() {
        if (receiverDialog != null) receiverDialog.dismiss();
        receiverDialog = null;
        receiverDialogId = "";
    }

    private void handleReceiverIntent(Intent intent) {
        String id = intent.getStringExtra(HubReceiverService.EXTRA_REQUEST);
        if (id == null) return;
        intent.removeExtra(HubReceiverService.EXTRA_REQUEST);
        JSONObject request = HubReceiverService.current(this);
        if (request != null && id.equals(request.optString("id"))) showPcRequest(request);
    }

    private void showPcRequest(JSONObject request) {
        if (!foreground || isFinishing() || isDestroyed()) return;
        if (request == null || request != HubReceiverService.current(this)
                || HubReceiverService.streamBusy()) {
            dismissPcRequest();
            return;
        }
        String id = request.optString("id");
        if (id.isEmpty() || id.equals(receiverDialogId)) return;
        dismissPcRequest();
        receiverDialogId = id;
        int degrees = request.optInt("orientation", 0);
        String link = request.optString("link", "auto");
        boolean automatic = request.optBoolean("autoOrientation", false);
        receiverDialog =
                HubStreamUi.hubDialog(this)
                        .setTitle("电脑请求使用此设备作为副屏")
                        .setMessage(
                                store.get("deviceName", "我的电脑")
                                        + " · "
                                        + ("usb".equals(link)
                                                ? "USB 有线"
                                                : "auto".equals(link) ? "自动选择" : "无线连接")
                                        + (store.tabletSize().isEmpty() ? "\n\n" + TABLET_TIPS : "")
                                        + "\n是否接受？")
                        .setPositiveButton(
                                "接受",
                                (dialog, which) -> {
                                    if (busy || !foreground || HubReceiverService.streamBusy()) {
                                        receiverDialogId = "";
                                        showProgress("请先完成或取消当前连接，再接受电脑请求。");
                                        return;
                                    }
                                    setBusy(true);
                                    showProgress("正在接受电脑的副屏请求…");
                                    HubReceiverService.respond(
                                            this,
                                            id,
                                            "accept",
                                            error -> {
                                                if (error != null) {
                                                    setBusy(false);
                                                    receiverDialogId = "";
                                                    showProgress(error.getMessage());
                                                    return;
                                                }
                                                HubReceiverService.respond(
                                                        this,
                                                        id,
                                                        "connecting",
                                                        connectingError -> {
                                                            setBusy(false);
                                                            if (connectingError != null) {
                                                                showProgress(
                                                                        connectingError
                                                                                .getMessage());
                                                                return;
                                                            }
                                                            if (!foreground || HubReceiverService.streamBusy()) return;
                                                            int initialOrientation =
                                                                    automatic
                                                                            ? HubDisplayCapabilities
                                                                                    .currentOrientation(
                                                                                            this)
                                                                            : degrees;
                                                            startSession(
                                                                    "tablet",
                                                                    link,
                                                                    null,
                                                                    initialOrientation,
                                                                    id,
                                                                    0,
                                                                    0,
                                                                    0,
                                                                    automatic);
                                                        });
                                            });
                                })
                        .setNegativeButton(
                                "拒绝",
                                (dialog, which) ->
                                        HubReceiverService.respond(
                                                this,
                                                id,
                                                "reject",
                                                error -> {
                                                    if (error != null)
                                                        showProgress(error.getMessage());
                                                }))
                        .setOnCancelListener(
                                dialog -> {
                                    receiverDialogId = "";
                                })
                        .create();
        receiverDialog.show();
        receiverDialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ACCENT_DARK);
        receiverDialog.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(TEXT);
    }

    private void refreshNetwork() {
        if (networkChecking || busy || loginRequest != null || browserLoginRevision != null) return;
        networkChecking = true;
        network.status(
                (state, error) -> {
                    networkChecking = false;
                    renderNetwork(state, error);
                });
    }

    private List<String> enableTailnetFallback(HubConnectBudget budget, boolean allowSnapshot)
            throws Exception {
        if (!store.transport().transport().usesAccount())
            throw new java.io.IOException("当前通道不会自动启用异地连接。");
        HubSessionCoordinator owner = activeCoordinator;
        EmbeddedNetwork.Status current = awaitNetworkStatus(budget, 5000);
        if (current == null || !current.loggedIn())
            throw new java.io.IOException("请在“账号与连接”登录账号，再连接电脑。");
        FallbackWait pending = new FallbackWait();
        pending.budget = budget;
        pending.owner = owner;
        pending.networkState = current;
        pending.trySavedFirst = allowSnapshot;
        pendingFallback = pending;
        main.post(
                () -> {
                    if (isDestroyed() || isFinishing()) {
                        completeFallback(
                                pending,
                                Collections.emptyList(),
                                new java.io.IOException("连接界面已关闭。"));
                        return;
                    }
                    if (fallbackExpired(pending)) return;
                    Intent consent = network.prepareVpn();
                    if (consent != null) {
                        showProgress("本地网络无法直连，请允许一次安全连接；之后会自动重试…");
                        try {
                            startActivityForResult(consent, REQUEST_AUTO_VPN);
                        } catch (Exception error) {
                            pendingFallback = null;
                            completeFallback(pending, Collections.emptyList(), error);
                        }
                    } else startFallbackTunnel(pending, true);
                });
        while (!pending.done.await(100, TimeUnit.MILLISECONDS)) if (fallbackExpired(pending)) break;
        if (pending.error != null) throw pending.error;
        return pending.hosts;
    }

    private boolean fallbackExpired(FallbackWait pending) {
        if (pending.completed) return true;
        try {
            pending.budget.check();
            if (isDestroyed() || pending.owner != activeCoordinator)
                throw new java.util.concurrent.CancellationException("连接已结束。");
            return false;
        } catch (Exception error) {
            completeFallback(pending, Collections.emptyList(), error);
            return true;
        }
    }

    private static boolean tunnelRunning(EmbeddedNetwork.Status state) {
        return state != null && state.vpnActive && "Running".equals(state.state);
    }

    private void startFallbackTunnel(FallbackWait pending, boolean useInitialStatus) {
        if (fallbackExpired(pending)) return;
        boolean running = tunnelRunning(pending.networkState);
        if (useInitialStatus && pending.trySavedFirst && running && EmbeddedVpnService.isTunnelActive()) {
            renderNetwork(pending.networkState, null);
            completeFallback(pending, windowsPeerHosts(pending.networkState), null);
            return;
        }
        showProgress("正在启动异地连接，可随时取消…");
        EmbeddedNetwork.Callback ready =
                (state, error) -> {
                    if (fallbackExpired(pending)) return;
                    renderNetwork(state, error);
                    if (error != null) {
                        completeFallback(
                                pending, Collections.emptyList(), new java.io.IOException(error));
                        return;
                    }
                    Thread waiter =
                            new Thread(
                                    () -> {
                                        try {
                                            long until =
                                                    android.os.SystemClock.elapsedRealtime()
                                                            + pending.budget.remaining(20000);
                                            while (!EmbeddedVpnService.isTunnelActive()
                                                    && android.os.SystemClock.elapsedRealtime()
                                                            < until) {
                                                if (fallbackExpired(pending)) return;
                                                Thread.sleep(100);
                                            }
                                            if (fallbackExpired(pending)) return;
                                            if (!EmbeddedVpnService.isTunnelActive())
                                                throw HubSessionCoordinator.FallbackTimeout.tunnel();
                                            showProgress("异地通道已建立，正在查找已绑定电脑…");
                                            awaitFallbackPeers(pending);
                                        } catch (Exception failure) {
                                            completeFallback(
                                                    pending, Collections.emptyList(), failure);
                                        }
                                    },
                                    "Hub-Tailnet-Fallback");
                    waiter.setDaemon(true);
                    waiter.start();
                };
        if (running) ready.complete(pending.networkState, null);
        else network.connect(ready);
    }

    void awaitFallbackPeers(FallbackWait pending) throws Exception {
        long peerUntil = android.os.SystemClock.elapsedRealtime() + pending.budget.remaining(6000);
        List<String> hosts;
        do {
            if (fallbackExpired(pending)) return;
            EmbeddedNetwork.Status status = awaitNetworkStatus(pending.budget, 3000);
            hosts = windowsPeerHosts(status);
            if (!hosts.isEmpty()) break;
            // After consent or a cold start, only a fresh running tunnel can skip peer discovery.
            if (pending.trySavedFirst && tunnelRunning(status) && status.loggedIn()
                    && EmbeddedVpnService.isTunnelActive()) break;
            Thread.sleep(250);
        } while (android.os.SystemClock.elapsedRealtime() < peerUntil);
        completeFallback(pending, hosts, null);
    }

    private EmbeddedNetwork.Status awaitNetworkStatus(HubConnectBudget budget, long maximumMs)
            throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<EmbeddedNetwork.Status> result = new AtomicReference<>();
        AtomicReference<String> error = new AtomicReference<>();
        network.status(
                (state, failure) -> {
                    result.set(state);
                    error.set(failure);
                    done.countDown();
                });
        long until = android.os.SystemClock.elapsedRealtime() + budget.remaining(maximumMs);
        while (!done.await(100, TimeUnit.MILLISECONDS)) {
            budget.check();
            if (android.os.SystemClock.elapsedRealtime() >= until)
                throw HubSessionCoordinator.FallbackTimeout.status();
        }
        budget.check();
        if (error.get() != null) throw new java.io.IOException(error.get());
        return result.get();
    }

    private List<String> windowsPeerHosts(EmbeddedNetwork.Status state) {
        if (state == null) return Collections.emptyList();
        java.util.LinkedHashSet<String> addresses = new java.util.LinkedHashSet<>();
        for (EmbeddedNetwork.Peer peer : state.peers)
            if (peer.online && "windows".equalsIgnoreCase(peer.operatingSystem))
                for (String host : peer.addresses)
                    if (HubRoutes.isUsableIpv4(host)) addresses.add(host);
        return new ArrayList<>(addresses);
    }

    private void completeFallback(FallbackWait pending, List<String> hosts, Exception error) {
        if (pending.completed) return;
        synchronized (pending) {
            if (pending.completed) return;
            pending.hosts = hosts;
            pending.error = error;
            pending.completed = true;
        }
        if (pendingFallback == pending) pendingFallback = null;
        pending.done.countDown();
    }

    private void renderNetwork(EmbeddedNetwork.Status state, String error) {
        if (isDestroyed()) return;
        if (error != null) {
            authorizationUrl = "";
            lastNetworkState = null;
            peerList.removeAllViews();
            networkStatus.setText(error);
            if (networkDetails != null) HubMotion.panelVisible(this, networkDetails, false, null);
            boolean usesAccount = store.transport().transport().usesAccount();
            HubMotion.panelVisible(this, remoteAccount, usesAccount, null);
            updateAccountActions(usesAccount, false, false);
            return;
        }
        if (state == null || !state.revision.equals(store.get("transportRevision", ""))) return;
        HubTransports.Settings settings;
        try {
            settings = store.transport();
        } catch (IllegalArgumentException invalid) {
            authorizationUrl = "";
            networkStatus.setText(invalid.getMessage());
            return;
        }
        lastNetworkState = state;
        revealNetworkDetails = false;
        HubMotion.panelVisible(this, remoteAccount, settings.transport().usesAccount(), null);
        authorizationUrl = HubTransports.authorizationUrl(settings, state.authorizationUrl);
        networkStatus.setText(
                state.message
                        + (settings.transport().usesAccount()
                                ? state.loggedIn() ? " · 已登录" : " · 需要登录"
                                : "")
                        + (settings.transport().usesAccount()
                                ? state.vpnActive ? " · VPN 已连接" : " · VPN 未连接"
                                : ""));
        if (liveBrowserLogin() && !state.loggedIn())
            networkStatus.setText(authorizationUrl.isEmpty() ? "等待浏览器授权。完成后请回到 InPalm。"
                    : "等待浏览器授权。完成后回到 InPalm，或复制授权链接在浏览器中打开。");
        renderNetworkDetails(state);
        updateAccountActions(settings.transport().usesAccount(), state.loggedIn(), state.vpnActive);
        peerList.removeAllViews();
        List<EmbeddedNetwork.Peer> visiblePeers = new ArrayList<>();
        java.util.Set<String> hiddenPeers =
                getSharedPreferences("streamhub_controls", MODE_PRIVATE)
                        .getStringSet("hidden_account_peers", java.util.Collections.emptySet());
        int removedPeers = 0;
        for (EmbeddedNetwork.Peer peer : state.peers)
            if ("windows".equalsIgnoreCase(peer.operatingSystem) && !peer.addresses.isEmpty()) {
                if (!peer.online && hiddenPeers.contains(accountPeerKey(peer))) removedPeers++;
                else visiblePeers.add(peer);
            }
        visiblePeers.sort((left, right) -> Boolean.compare(right.online, left.online));
        LinearLayout offlineList = column();
        long offlineCount = visiblePeers.stream().filter(peer -> !peer.online).count();
        for (EmbeddedNetwork.Peer peer : visiblePeers) {
            Button entry = new Button(this);
            entry.setStateListAnimator(null);
            entry.setElevation(0);
            String route =
                    peer.routeText == null || peer.routeText.isEmpty() ? "路径未知" : peer.routeText;
            HubButtons.apply(entry, false);
            entry.setText(
                    peer.name
                            + "\n"
                            + (peer.online ? "在线 · " + route : "离线")
                            + " · "
                            + android.text.TextUtils.join("、", peer.addresses));
            entry.setTextColor(peer.online ? TEXT : MUTED);
            entry.setTextSize(14);
            entry.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            entry.setPadding(dp(14), dp(8), dp(14), dp(8));
            entry.setAllCaps(false);
            entry.setMinHeight(dp(68));
            GradientDrawable peerBackground = new GradientDrawable();
            peerBackground.setColor(FIELD);
            peerBackground.setCornerRadius(dp(8));
            peerBackground.setStroke(dp(1), BORDER);
            entry.setBackground(
                    new RippleDrawable(
                            android.content.res.ColorStateList.valueOf(RIPPLE),
                            peerBackground,
                            null));
            LinearLayout peerRow = new LinearLayout(this);
            peerRow.setGravity(Gravity.CENTER_VERTICAL);
            peerRow.addView(entry, new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams peerSize = new LinearLayout.LayoutParams(-1, -2);
            peerSize.topMargin = dp(6);
            (peer.online ? peerList : offlineList).addView(peerRow, peerSize);
            entry.setEnabled(peer.online && !busy);
            entry.setContentDescription(
                    peer.name
                            + (peer.online ? "，在线，打开绑定表单" : "，离线，无法选择")
                            + "，"
                            + android.text.TextUtils.join("、", peer.addresses));
            if (!peer.online) {
                Button remove =
                        textButton(
                                peerRow,
                                "移除",
                                ACCENT_DARK,
                                v ->
                                        HubStreamUi.hubDialog(this)
                                                .setTitle("从本机列表移除？")
                                                .setMessage(
                                                        peer.name
                                                                + "\n"
                                                                + android.text.TextUtils.join(
                                                                        "、", peer.addresses)
                                                                + "\n仅从本机隐藏离线记录，不删除账号内设备，也不会更换当前绑定。")
                                                .setNegativeButton("取消", null)
                                                .setPositiveButton(
                                                        "移除",
                                                        (d, w) -> {
                                                            android.content.SharedPreferences
                                                                    prefs =
                                                                            getSharedPreferences(
                                                                                    "streamhub_controls",
                                                                                    MODE_PRIVATE);
                                                            java.util.Set<String> next =
                                                                    new java.util.HashSet<>(
                                                                            prefs.getStringSet(
                                                                                    "hidden_account_peers",
                                                                                    java.util
                                                                                            .Collections
                                                                                            .emptySet()));
                                                            next.add(accountPeerKey(peer));
                                                            if (prefs.edit()
                                                                    .putStringSet(
                                                                            "hidden_account_peers",
                                                                            next)
                                                                    .commit())
                                                                renderNetwork(
                                                                        lastNetworkState, null);
                                                            else
                                                                android.widget.Toast.makeText(
                                                                                this,
                                                                                "记录未移除，请重试",
                                                                                android.widget.Toast
                                                                                        .LENGTH_LONG)
                                                                        .show();
                                                        })
                                                .show());
                remove.setContentDescription(
                        "从本机列表移除 "
                                + peer.name
                                + "，"
                                + android.text.TextUtils.join("、", peer.addresses));
                LinearLayout.LayoutParams removeSize = new LinearLayout.LayoutParams(dp(64), -2);
                removeSize.leftMargin = dp(8);
                remove.setLayoutParams(removeSize);
                remove.setGravity(Gravity.CENTER);
                remove.setMinWidth(0);
                remove.setEnabled(!busy);
            }
            entry.setOnClickListener(
                    v -> {
                        if (!peer.online || busy) return;
                        fullBindingOpen = true;
                        refreshBindingSummary();
                        hosts.setText(android.text.TextUtils.join(",", peer.addresses));
                        showPage(1);
                        showProgress("待绑定：" + peer.name + "。填写绑定码后验证，成功前不会更换当前电脑。");
                        android.widget.Toast.makeText(
                                        this, "已带入绑定表单，尚未保存", android.widget.Toast.LENGTH_SHORT)
                                .show();
                    });
        }
        if (offlineCount > 0) {
            String offlineLabel = "离线电脑（" + offlineCount + "） ";
            textButton(
                    peerList,
                    (showOfflinePeers ? "收起" : "查看")
                            + offlineLabel
                            + (showOfflinePeers ? "▴" : "▾"),
                    ACCENT_DARK,
                    v -> {
                        showOfflinePeers = !showOfflinePeers;
                        ((Button) v)
                                .setText(
                                        (showOfflinePeers ? "收起" : "查看")
                                                + offlineLabel
                                                + (showOfflinePeers ? "▴" : "▾"));
                        HubMotion.panelVisible(this, offlineList, showOfflinePeers, null);
                    });
            HubMotion.panelVisible(this, offlineList, showOfflinePeers, null);
            peerList.addView(offlineList);
        }
        if (removedPeers > 0)
            textButton(
                    peerList,
                    "恢复本机已移除的离线记录（" + removedPeers + "）",
                    ACCENT_DARK,
                    v -> {
                        if (getSharedPreferences("streamhub_controls", MODE_PRIVATE)
                                .edit()
                                .remove("hidden_account_peers")
                                .commit()) renderNetwork(lastNetworkState, null);
                        else
                            android.widget.Toast.makeText(
                                            this, "记录未恢复，请重试", android.widget.Toast.LENGTH_LONG)
                                    .show();
                    });
        if (peerList.getChildCount() == 0)
            peerList.addView(
                    label(
                            settings.transport().usesAccount()
                                    ? "登录后显示同账号的 Windows 电脑。"
                                    : "当前通道使用已绑定的电脑地址，无需云账号。",
                            13,
                            MUTED));
    }

    private String accountPeerKey(EmbeddedNetwork.Peer peer) {
        java.util.List<String> addresses = new java.util.ArrayList<>(peer.addresses);
        java.util.Collections.sort(addresses);
        return selectedProviderIndex()
                + "|"
                + providerServer.getText().toString().trim()
                + "|"
                + android.text.TextUtils.join(",", addresses);
    }

    private String peerAddressSummary(List<String> addresses) {
        if (addresses == null || addresses.isEmpty()) return "地址未知";
        String value = addresses.get(0);
        String[] parts = value.split("\\.");
        return parts.length == 4 ? parts[0] + "." + parts[1] + ".••.••" : "地址已隐藏";
    }

    private void updateAccountActions(boolean usesAccount, boolean loggedIn, boolean vpnActive) {
        if (loginAccountButton == null) return;
        loginAccountButton.setVisibility(usesAccount && !loggedIn ? View.VISIBLE : View.GONE);
        authorizationButton.setVisibility(
                usesAccount && !loggedIn && !authorizationUrl.isEmpty() ? View.VISIBLE : View.GONE);
        copyAuthorizationButton.setVisibility(
                usesAccount && !loggedIn && !authorizationUrl.isEmpty() ? View.VISIBLE : View.GONE);
        connectNetworkButton.setVisibility(
                usesAccount && loggedIn && !vpnActive ? View.VISIBLE : View.GONE);
        disconnectNetworkButton.setVisibility(
                usesAccount && loggedIn && vpnActive ? View.VISIBLE : View.GONE);
        logoutAccountButton.setVisibility(usesAccount && loggedIn ? View.VISIBLE : View.GONE);
        renderLoginActions();
    }

    private void renderNetworkDetails(EmbeddedNetwork.Status state) {
        if (networkDetails == null) return;
        if (state == null) {
            HubMotion.panelVisible(this, networkDetails, false, null);
            return;
        }
        String account =
                state.account.isEmpty()
                        ? ""
                        : (revealNetworkDetails ? state.account : maskAccount(state.account));
        String addresses =
                state.addresses.isEmpty()
                        ? ""
                        : (revealNetworkDetails
                                ? android.text.TextUtils.join(" / ", state.addresses)
                                : maskAddresses(state.addresses));
        String details =
                account.isEmpty() && addresses.isEmpty()
                        ? "当前通道不显示账号地址。"
                        : (account.isEmpty()
                                ? "地址：" + addresses
                                : "账号："
                                        + account
                                        + (addresses.isEmpty() ? "" : "\n地址：" + addresses));
        networkDetails.setText(details + (revealNetworkDetails ? "\n点按隐藏详情" : "\n点按查看完整信息"));
        networkDetails.setContentDescription(
                revealNetworkDetails ? "连接账号和地址，点按隐藏" : "连接账号和地址已遮盖，点按查看完整信息");
        HubMotion.panelVisible(this, networkDetails, true, null);
    }

    private String maskAccount(String value) {
        int at = value.indexOf('@');
        if (at <= 1) return "•••";
        return value.substring(0, 1) + "•••" + value.substring(at);
    }

    private String maskAddresses(List<String> values) {
        List<String> masked = new ArrayList<>();
        for (String value : values) {
            String[] parts = value.split("\\.");
            if (parts.length == 4) masked.add(parts[0] + "." + parts[1] + ".••.••");
            else masked.add("•••");
        }
        return android.text.TextUtils.join(" / ", masked);
    }

    private void openAuthorization() {
        if (authorizationUrl.isEmpty()) {
            showProgress("授权地址尚未就绪，请先点“登录连接账号”。");
            return;
        }
        String safe;
        try {
            safe = HubTransports.authorizationUrl(store.transport(), authorizationUrl);
        } catch (IllegalArgumentException error) {
            safe = "";
        }
        if (safe.isEmpty()) {
            authorizationUrl = "";
            showProgress("授权地址未通过当前通道校验。");
            return;
        }
        try {
            beginBrowserWait();
            networkStatus.setText("等待浏览器授权。完成后请回到 InPalm。");
            loginBrowserOpen = true;
            loginReadyNotified = false;
            loginPollUntil = android.os.SystemClock.elapsedRealtime() + 120000;
            startActivity(HubBrowserAuthorization.open(this, store.transport(), safe));
            main.removeCallbacks(loginPoll);
            main.postDelayed(loginPoll, 1500);
        } catch (Exception e) {
            endBrowserLogin(null);
            showProgress("请复制授权链接，在浏览器中打开。");
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQUEST_LOGIN_VPN) {
            if (!loginVpnConsent) return;
            loginVpnConsent = false;
            if (result == RESULT_OK && liveBrowserLogin()) connectAfterBrowserLogin();
            else endBrowserLogin("未授权建立异地连接；局域网和 USB 仍可使用。");
            return;
        }
        if (request == REQUEST_AUTO_VPN) {
            FallbackWait pending = pendingFallback;
            pendingFallback = null;
            if (pending == null) return;
            if (pending.completed) return;
            if (result == RESULT_OK) startFallbackTunnel(pending, false);
            else
                completeFallback(
                        pending,
                        Collections.emptyList(),
                        new java.io.IOException("未允许安全连接；本地热点无法直连时，请到“连接”页面完成异地网络授权。"));
            return;
        }
        if (request == 81) {
            if (result == RESULT_OK) network.connect(this::renderNetwork);
            else showProgress("未授权建立异地连接；局域网和 USB 仍可使用。");
        }
    }
}
