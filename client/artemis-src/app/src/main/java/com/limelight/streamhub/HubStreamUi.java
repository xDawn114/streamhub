package com.limelight.streamhub;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import java.util.function.Consumer;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.limelight.R;
import org.json.JSONArray;
import org.json.JSONObject;

/** One explicit dark palette for streaming controls and their secondary menus. */
public final class HubStreamUi {
    public static final int BACKGROUND = 0xFF101011,
            SURFACE = 0xFF18181A,
            CARD = 0x20FFFFFF,
            BORDER = 0x3AFFFFFF;
    public static final int TEXT = 0xFFF5F5F6, MUTED = 0xFFC1C1C5, ACCENT = 0xFFADCCFF;
    public static final int SELECTED = 0xFF193967, DANGER = 0xFFFFB4BC, SUCCESS = 0xFF77DCB2;
    public static final int WARNING = 0xFFFFCD70;
    public static final int PRIMARY = 0xFF2865CC;

    private HubStreamUi() {}

    static int ripple(Context context) {
        return 0x24FFFFFF;
    }

    public static Context context(Context source) {
        return new ContextThemeWrapper(source, R.style.HubControlDialog);
    }

    public static Context hubContext(Context source) {
        return new ContextThemeWrapper(
                source,
                HubTheme.isDark(source) ? R.style.HubControlDialog : R.style.HubControlDialogLight);
    }

    public static AlertDialog.Builder dialog(Context source) {
        return builder(source, context(source), R.style.HubControlDialog, true);
    }

    public static AlertDialog.Builder hubDialog(Context source) {
        return builder(
                source,
                hubContext(source),
                HubTheme.isDark(source) ? R.style.HubControlDialog : R.style.HubControlDialogLight,
                false);
    }

    private static AlertDialog.Builder builder(
            Context source, Context themed, int theme, boolean streaming) {
        return new AlertDialog.Builder(themed, theme) {
            @Override
            public AlertDialog create() {
                AlertDialog dialog = super.create();
                // Works for both builder.show() and create()/setOnShowListener()/show().
                // A caller's validation listener must not bypass shared sizing and colors.
                Window dialogWindow = dialog.getWindow();
                HubGlass glass = new HubGlass(source, HubTheme.CARD_RADIUS, streaming).veil();
                dialogWindow.setBackgroundDrawable(glass);
                boolean reduced = HubMotion.reduced(source);
                dialogWindow.setWindowAnimations(reduced ? 0 : R.style.HubDialogMotion);
                dialogWindow
                        .getDecorView()
                        .addOnAttachStateChangeListener(
                                new View.OnAttachStateChangeListener() {
                                    private Consumer<Boolean> blur;

                                    @Override
                                    public void onViewAttachedToWindow(View view) {
                                        keepColors(view);
                                        Window window = dialog.getWindow();
                                        if (Build.VERSION.SDK_INT >= 31 && !reduced && !streaming)
                                            blur = WindowBlur.attach(window, source);
                                        view.post(
                                                () -> {
                                                    styleChoices(dialog, source, streaming);
                                                    if (streaming && dialog.isShowing()) {
                                                        alignMessage(dialog);
                                                        HubStreamFrost.sample(
                                                                source, view, window, glass);
                                                    }
                                                });
                                        android.util.DisplayMetrics metrics =
                                                source.getResources().getDisplayMetrics();
                                        int width =
                                                Math.round(
                                                        HubWindowLayout.of(source).widthDp
                                                                * metrics.density);
                                        dialog.getWindow()
                                                .setLayout(
                                                        Math.max(
                                                                1,
                                                                Math.min(
                                                                        Math.round(
                                                                                520
                                                                                        * metrics.density),
                                                                        width
                                                                                - Math.round(
                                                                                        32
                                                                                                * metrics.density))),
                                                        -2);
                                        HubMotion.popupIn(
                                                source, dialog.getWindow().getDecorView());
                                    }

                                    @Override
                                    public void onViewDetachedFromWindow(View view) {
                                        glass.clearSample();
                                        if (Build.VERSION.SDK_INT >= 31 && blur != null) {
                                            WindowBlur.detach(dialog.getWindow(), blur);
                                            blur = null;
                                        }
                                    }
                                });
                return dialog;
            }
        };
    }

    private static void alignMessage(AlertDialog dialog) {
        TextView message = dialog.findViewById(android.R.id.message);
        int id = dialog.getContext().getResources().getIdentifier("alertTitle", "id", "android");
        View title = id == 0 ? null : dialog.findViewById(id);
        if (message == null || title == null) return;
        message.getViewTreeObserver()
                .addOnGlobalLayoutListener(
                        new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                            @Override
                            public void onGlobalLayout() {
                                message.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                                int[] titleAt = new int[2], bodyAt = new int[2];
                                title.getLocationInWindow(titleAt);
                                message.getLocationInWindow(bodyAt);
                                int inset =
                                        Math.max(
                                                0, titleAt[0] + title.getPaddingLeft() - bodyAt[0]);
                                message.setPadding(
                                        inset,
                                        message.getPaddingTop(),
                                        inset,
                                        message.getPaddingBottom());
                            }
                        });
        message.requestLayout();
    }

    private static void styleChoices(AlertDialog dialog, Context source, boolean streaming) {
        android.widget.ListView list = dialog.getListView();
        if (list == null || list.getChoiceMode() != android.widget.ListView.CHOICE_MODE_SINGLE)
            return;
        int selected = streaming ? SELECTED : HubTheme.selected(source);
        list.setOnHierarchyChangeListener(
                new ViewGroup.OnHierarchyChangeListener() {
                    @Override
                    public void onChildViewRemoved(View parent, View child) {}

                    @Override
                    public void onChildViewAdded(View parent, View child) {
                        choiceRow(child, selected, source);
                    }
                });
        for (int i = 0; i < list.getChildCount(); i++)
            choiceRow(list.getChildAt(i), selected, source);
    }

    private static void choiceRow(View child, int color, Context source) {
        GradientDrawable capsule = HubUiKit.rounded(source, color, 12);
        android.graphics.drawable.StateListDrawable states =
                new android.graphics.drawable.StateListDrawable();
        states.addState(new int[] {android.R.attr.state_checked}, capsule);
        states.addState(new int[] {android.R.attr.state_activated}, capsule);
        states.addState(new int[] {}, new android.graphics.drawable.ColorDrawable(0));
        child.setMinimumHeight(HubUiKit.dp(source, 48));
        GradientDrawable mask = HubUiKit.rounded(source, android.graphics.Color.WHITE, 12);
        child.setBackground(
                new android.graphics.drawable.InsetDrawable(
                        new android.graphics.drawable.RippleDrawable(
                                android.content.res.ColorStateList.valueOf(HubTheme.ripple(source)),
                                states,
                                mask),
                        HubUiKit.dp(source, 10),
                        HubUiKit.dp(source, 2),
                        HubUiKit.dp(source, 10),
                        HubUiKit.dp(source, 2)));
    }

    private static final class WindowBlur {
        static Consumer<Boolean> attach(Window window, Context source) {
            WindowManager manager = window.getWindowManager();
            Consumer<Boolean> listener =
                    enabled -> {
                        HubOptics optics = HubTheme.optics(source);
                        boolean blur =
                                enabled
                                        && optics.material() == HubOptics.DYNAMIC
                                        && !HubMotion.reduced(source)
                                        && !HubAurora.powerSaver(source);
                        window.setBackgroundBlurRadius(blur ? (optics.heavy ? 40 : 22) : 0);
                        WindowManager.LayoutParams attributes = window.getAttributes();
                        attributes.setBlurBehindRadius(blur ? (optics.heavy ? 32 : 16) : 0);
                        if (blur) attributes.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
                        else attributes.flags &= ~WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
                        attributes.dimAmount = blur ? 0.18f : 0.24f;
                        window.setAttributes(attributes);
                    };
            manager.addCrossWindowBlurEnabledListener(listener);
            return listener;
        }

        static void detach(Window window, Consumer<Boolean> listener) {
            window.getWindowManager().removeCrossWindowBlurEnabledListener(listener);
        }
    }

    public static void keepColors(View view) {
        if (Build.VERSION.SDK_INT >= 29) view.setForceDarkAllowed(false);
    }

    public static View diagnosticsView(Context source, String sessionSummary) {
        float density = source.getResources().getDisplayMetrics().density;
        ScrollView scroll = new ScrollView(source);
        scroll.setFillViewport(false);
        scroll.setClipToPadding(true);
        scroll.setPadding(dp(density, 8), 0, dp(density, 8), 0);
        int maxHeight =
                Math.min(
                        dp(density, 520),
                        Math.round(HubWindowLayout.of(source).heightDp * density * 0.56f));
        scroll.setLayoutParams(
                new ViewGroup.LayoutParams(-1, Math.max(dp(density, 160), maxHeight)));

        scroll.addView(
                diagnosticsContent(source, sessionSummary, false),
                new ScrollView.LayoutParams(-1, -2));
        return scroll;
    }

    public static View diagnosticsContent(
            Context source, String sessionSummary, boolean streaming) {
        int text = streaming ? TEXT : HubTheme.text(source),
                muted = streaming ? MUTED : HubTheme.muted(source);
        int field = streaming ? CARD : HubTheme.field(source),
                border = streaming ? BORDER : HubTheme.border(source);
        int warning = streaming ? WARNING : HubTheme.warning(source);
        float density = source.getResources().getDisplayMetrics().density;
        LinearLayout content = new LinearLayout(source);
        content.setOrientation(LinearLayout.VERTICAL);
        boolean missingBreakdown = false;
        String failure = null;
        try {
            JSONObject diagnostic = new JSONObject(HubSessionDiagnostics.read(source));
            JSONObject coverage = HubSessionDiagnostics.startupCoverage(diagnostic);
            missingBreakdown =
                    coverage.optBoolean("available") && coverage.optLong("measuredMs") == 0;
            JSONObject phases = diagnostic.optJSONObject("phases");
            long started = diagnostic.optLong("startedAt", 0);
            if (!streaming && started > 0) {
                String mode = "tablet".equals(diagnostic.optString("mode")) ? "副屏" : "远程桌面";
                String route = diagnostic.optString("route");
                String channel = "lan".equals(route) || "usb".equals(route) || "remote".equals(route)
                        ? HubTransportProbe.label(route) + " · " : "";
                String when = android.text.format.DateFormat.format("MM-dd HH:mm", started).toString();
                content.addView(text(source, mode + " · " + channel + when, 14, muted),
                        spaced(density, 0, 4, 4));
            }
            long firstFrame = phases == null ? -1 : phases.optLong("first-frame", -1);
            if (firstFrame >= 0) {
                TextView exact = text(source, "首帧渲染 " + firstFrame + " ms", 14, text);
                exact.setContentDescription("首帧渲染耗时 " + firstFrame + " 毫秒");
                content.addView(exact, spaced(density, 0, 4, 4));
                String trace = diagnostic.optString("traceId");
                TextView identifier = text(source, "诊断编号 " + trace, 12, muted);
                identifier.setTextIsSelectable(true);
                identifier.setContentDescription("诊断编号 " + trace);
                content.addView(identifier, spaced(density, 0, 0, 4));
            }
            failure = HubConnectionFeedback.sessionHint(diagnostic);
            if (failure != null) {
                addSectionTitle(source, content, firstFrame >= 0 ? "串流中断" : "连接未完成", warning, density);
                content.addView(text(source, failure, 14, text), spaced(density, 0, 0, 8));
            }
        } catch (org.json.JSONException ignored) {
        }
        JSONArray timeline = HubSessionDiagnostics.timeline(source);
        if (timeline.length() > 0 || failure == null)
            addSectionTitle(source, content, "连接阶段", text, density);
        if (timeline.length() == 0 && failure == null) {
            content.addView(
                    text(source, "暂无阶段记录。完成一次连接后会显示各阶段耗时。", 14, muted), spaced(density, 0, 0, 8));
        } else if (timeline.length() > 0) {
            if (missingBreakdown)
                content.addView(
                        text(source, "阶段记录不完整，暂无可用的连接耗时分段。", 14, muted), spaced(density, 0, 0, 8));
            for (int i = 0; i < timeline.length(); i++) {
                JSONObject row = timeline.optJSONObject(i);
                if (row == null
                        || row.optBoolean("summary")
                        || "首帧渲染".equals(row.optString("label"))
                        || "首帧".equals(row.optString("label"))
                        || (row.has("durationMs") && row.optLong("durationMs") == 0)) continue;
                if (missingBreakdown && "尚未归因的等待".equals(row.optString("label"))) continue;
                String kind = row.optString("kind");
                String value =
                        "event".equals(kind)
                                ? "连接后 " + duration(row.optLong("eventMs", -1))
                                : "checkpoint".equals(kind)
                                        ? "检查时 " + duration(row.optLong("checkpointMs", -1))
                                        : duration(row.optLong("durationMs", -1));
                boolean slowest = row.optBoolean("slowest");
                String label = row.optString("label") + (slowest ? " · 最慢" : "");
                addTableRow(
                        source,
                        content,
                        label,
                        value,
                        row.optInt("depth", 0),
                        muted,
                        slowest ? warning : text,
                        field,
                        border,
                        slowest ? warning : border,
                        density);
            }
        }

        addSectionTitle(source, content, "帧率与延迟", text, density);
        JSONObject performance = HubSessionDiagnostics.performanceSummary(source);
        if (!performance.optBoolean("available")) {
            content.addView(
                    text(source, "暂无采样。完成一次串流后会显示实际帧率、面板刷新率与延迟。", 14, muted),
                    spaced(density, 0, 0, 8));
        } else {
            JSONArray metrics = performance.optJSONArray("rows");
            if (metrics != null)
                for (int i = 0; i < metrics.length(); i++) {
                    JSONObject metric = metrics.optJSONObject(i);
                    if (metric != null)
                        addTableRow(
                                source,
                                content,
                                metric.optString("label"),
                                metric.optString("value"),
                                0,
                                muted,
                                text,
                                field,
                                border,
                                border,
                                density);
                }
        }
        if (sessionSummary != null && !sessionSummary.trim().isEmpty()) {
            addSectionTitle(source, content, "当前串流", text, density);
            content.addView(text(source, sessionSummary, 14, muted), spaced(density, 0, 0, 8));
        }
        return content;
    }

    private static void addSectionTitle(
            Context context, LinearLayout parent, String label, int color, float density) {
        TextView title = text(context, label, 15, color);
        title.setTypeface(null, Typeface.BOLD);
        parent.addView(title, spaced(density, 0, 10, 4));
    }

    private static void addTableRow(
            Context context,
            LinearLayout parent,
            String label,
            String value,
            int depth,
            int labelColor,
            int valueColor,
            int fill,
            int border,
            int stroke,
            float density) {
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(density, 42));
        row.setPadding(dp(density, 10), dp(density, 5), dp(density, 10), dp(density, 5));
        if (stroke != border) {
            GradientDrawable emphasis = new GradientDrawable();
            emphasis.setColor(fill);
            emphasis.setCornerRadius(dp(density, 6));
            emphasis.setStroke(dp(density, 1), stroke);
            row.setBackground(emphasis);
        }
        TextView name = text(context, label, 13, labelColor);
        name.setGravity(Gravity.CENTER_VERTICAL);
        name.setPadding(dp(density, depth * 12), 0, dp(density, 8), 0);
        row.addView(name, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView metric = text(context, value, 13, valueColor);
        metric.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        metric.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_END);
        row.addView(metric, new LinearLayout.LayoutParams(0, -2, 1.2f));
        parent.addView(row, spaced(density, 0, 0, 2));
    }

    private static TextView text(Context context, String value, int size, int color) {
        TextView view = new TextView(context);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(Math.round(context.getResources().getDisplayMetrics().density * 2), 1f);
        return view;
    }

    private static LinearLayout.LayoutParams spaced(float density, int width, int top, int bottom) {
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(width == 0 ? -1 : width, -2);
        params.topMargin = dp(density, top);
        params.bottomMargin = dp(density, bottom);
        return params;
    }

    private static int dp(float density, int value) {
        return HubUiKit.dp(density, value);
    }

    private static String duration(long millis) {
        if (millis < 0) return "暂无";
        return millis + " ms";
    }
}
