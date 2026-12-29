package com.limelight.streamhub;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.limelight.streamhub.HubQuickBarModel.Item;

/** In-session controls: dialogs stay in the player window; no settings Activity on the back stack. */
final class HubQuickBarView {
    private final Activity activity;
    private final FrameLayout parent;
    private final RtInputToolbar toolbar;
    private final RtInputToolbar.Callbacks callbacks;
    private final HubDialogFocus menuFocus;
    private final HubToolbarPosition position, floatingPosition, landscapePosition;
    private HubToolbarPosition activePosition;
    private final FrameLayout shell;
    private final LinearLayout bar, keys;
    private final HorizontalScrollView scroll;
    private final ScrollView verticalScroll;
    private final HubGlass glass;
    private final Button grip, keyboard, image, more;
    private AlertDialog dialog;
    private boolean folded, ime, vertical, wasVisible;
    private int shortcutWidth;
    private int lastVerticalViewportHeight = -1;
    private int lastVerticalSafeHeight = -1;
    private View transferStart;
    private ValueAnimator verticalSnap;
    private boolean verticalScrollGestureActive;
    private final Runnable settleVerticalScroll = this::settleVerticalScroll;

    HubQuickBarView(Activity activity, FrameLayout parent, RtInputToolbar toolbar,
            RtInputToolbar.Callbacks callbacks, SharedPreferences prefs) {
        this.activity = activity;
        this.parent = parent;
        this.toolbar = toolbar;
        this.callbacks = callbacks;
        menuFocus = new HubDialogFocus(activity);
        position = new HubToolbarPosition(activity, prefs, toolbar::refreshLayout, "quick_bar");
        floatingPosition = new HubToolbarPosition(activity, prefs, toolbar::refreshLayout, "quick_bar_floating_ime");
        landscapePosition = new HubToolbarPosition(activity, prefs, toolbar::refreshLayout, "quick_bar_landscape");
        shell = new FrameLayout(activity);
        shell.setClipChildren(false);
        shell.setClipToPadding(false);
        shell.setBackgroundColor(Color.TRANSPARENT);
        bar = new LinearLayout(activity);
        bar.setClickable(true);
        glass = HubGlass.controlPanel(activity);
        bar.setBackground(glass);
        HubUiKit.lift(bar, 6);
        bar.setClipToOutline(true);
        HubStreamUi.keepColors(bar);
        shell.addView(bar, new FrameLayout.LayoutParams(0, 0, Gravity.CENTER));
        grip = button("≡", () -> {
            folded = !folded;
            toolbar.refreshLayout();
        });
        grip.setContentDescription("拖动快捷栏，轻点收起或展开");
        grip.setOnTouchListener((v, e) -> activePosition.handleDrag(shell, false, e, () -> {}, v::performClick));
        keyboard = fixed("键盘", HubQuickBarModel.KEYBOARD);
        image = fixed("图片", HubQuickBarModel.IMAGE);
        keys = new LinearLayout(activity);
        scroll = new HorizontalScrollView(activity) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                if (MeasureSpec.getMode(widthSpec) == MeasureSpec.EXACTLY) {
                    fitShortcutKeys(MeasureSpec.getSize(widthSpec));
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        verticalScroll = new ScrollView(activity) {
            @Override public boolean onTouchEvent(MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    verticalScrollGestureActive = true;
                    cancelVerticalSnap();
                }
                boolean handled = super.onTouchEvent(event);
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    verticalScrollGestureActive = false;
                    scheduleVerticalSnap();
                }
                return handled;
            }

            @Override protected void onScrollChanged(int x, int y, int oldX, int oldY) {
                super.onScrollChanged(x, y, oldX, oldY);
                if (!verticalScrollGestureActive) scheduleVerticalSnap();
            }
        };
        verticalScroll.setVerticalScrollBarEnabled(false);
        verticalScroll.addOnLayoutChangeListener((view, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom) -> {
            int rowHeight = toolbar.dp(48);
            int bottomPadding = (bottom - top) % rowHeight;
            if (view.getPaddingBottom() != bottomPadding)
                view.setPadding(0, view.getPaddingTop(), 0, bottomPadding);
        });
        more = button("⋯", this::menu);
        more.setContentDescription("传输与剪贴板，长按编辑快捷栏");
        more.setTextSize(20);
        configureOrientation(false);
        rebuild();
    }

    private Button fixed(String name, String action) {
        Item item = new Item(name, action);
        return button(name, () -> run(item));
    }

    private Button button(String label, Runnable click) {
        Button button = toolbar.action(label, click, false);
        button.setSingleLine();
        button.setTextSize(13);
        button.setMinWidth(toolbar.dp(48));
        button.setMinHeight(toolbar.dp(48));
        button.setPadding(toolbar.dp(1), 0, toolbar.dp(1), 0);
        button.setBackground(toolbar.buttonBackground(0x28FFFFFF, 0x46FFFFFF, 12));
        HubUiKit.lift(button, 1);
        button.setOnLongClickListener(view -> { edit(); return true; });
        return button;
    }

    private void rebuild() {
        HubQuickBarModel model = HubQuickBarModel.load(activity);
        transferStart = null;
        keys.removeAllViews();
        keys.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        for (Item item : model.activeGroup().items) {
            if (HubQuickBarModel.IMAGE.equals(item.action) && "图片".equals(item.name)
                    || HubQuickBarModel.KEYBOARD.equals(item.action) && "键盘".equals(item.name)) continue;
            Button button = button(item.name, () -> run(item));
            button.setSingleLine(!vertical);
            if (vertical) button.setMaxLines(2);
            button.setContentDescription(item.label() + "，长按编辑快捷栏");
            keys.addView(button, keyLayoutParams());
            if (transferStart == null && (HubQuickBarModel.FILE.equals(item.action)
                    || HubQuickBarModel.QUICK_SAVE.equals(item.action))) transferStart = button;
        }
        shortcutWidth = -1;
        scroll.scrollTo(0, 0);
        verticalScroll.scrollTo(0, 0);
    }

    private LinearLayout.LayoutParams keyLayoutParams() {
        return vertical
                ? new LinearLayout.LayoutParams(-1, toolbar.dp(48))
                : new LinearLayout.LayoutParams(-2, -1);
    }

    private void scheduleVerticalSnap() {
        verticalScroll.removeCallbacks(settleVerticalScroll);
        verticalScroll.postDelayed(settleVerticalScroll, 90);
    }

    private void cancelVerticalSnap() {
        verticalScroll.removeCallbacks(settleVerticalScroll);
        if (verticalSnap != null) {
            verticalSnap.cancel();
            verticalSnap = null;
        }
    }

    private void settleVerticalScroll() {
        if (!vertical || !verticalScroll.isShown() || verticalScrollGestureActive) return;
        View content = verticalScroll.getChildAt(0);
        if (content == null) return;
        int viewport = verticalScroll.getHeight()
                - verticalScroll.getPaddingTop() - verticalScroll.getPaddingBottom();
        int range = Math.max(0, content.getHeight() - viewport);
        int start = verticalScroll.getScrollY();
        int target = nearestShortcutRow(start, range, toolbar.dp(48));
        if (target == start) return;
        cancelVerticalSnap();
        if (HubMotion.reduced(activity)) {
            verticalScroll.scrollTo(0, target);
            return;
        }
        ValueAnimator animation = ValueAnimator.ofInt(start, target);
        verticalSnap = animation;
        animation.setDuration(HubMotion.FAST_MS);
        animation.setInterpolator(HubMotion.curve());
        animation.addUpdateListener(value -> verticalScroll.scrollTo(0, (int) value.getAnimatedValue()));
        animation.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animator) {
                if (verticalSnap == animation) verticalSnap = null;
            }

            @Override public void onAnimationCancel(Animator animator) {
                if (verticalSnap == animation) verticalSnap = null;
            }
        });
        animation.start();
    }

    static int nearestShortcutRow(int scrollY, int range, int rowHeight) {
        int clamped = Math.max(0, Math.min(scrollY, range));
        return Math.min(range, Math.round(clamped / (float) rowHeight) * rowHeight);
    }

    private void configureOrientation(boolean sideDock) {
        if (vertical == sideDock && bar.getChildCount() > 0) return;
        vertical = sideDock;
        bar.removeAllViews();
        bar.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        ViewGroup keysParent = (ViewGroup) keys.getParent();
        if (keysParent != null) keysParent.removeView(keys);
        if (vertical) {
            lastVerticalViewportHeight = -1;
            lastVerticalSafeHeight = -1;
            verticalScroll.addView(keys, new FrameLayout.LayoutParams(-1, -2));
            grip.setSingleLine(false);
            keyboard.setSingleLine(false);
            image.setSingleLine(false);
            more.setSingleLine(false);
            keyboard.setMaxLines(2);
            image.setMaxLines(2);
            bar.addView(grip, new LinearLayout.LayoutParams(-1, toolbar.dp(44)));
            bar.addView(keyboard, new LinearLayout.LayoutParams(-1, toolbar.dp(48)));
            bar.addView(image, new LinearLayout.LayoutParams(-1, toolbar.dp(48)));
            bar.addView(verticalScroll, new LinearLayout.LayoutParams(-1, 0, 1));
            bar.addView(more, new LinearLayout.LayoutParams(-1, toolbar.dp(48)));
        } else {
            lastVerticalViewportHeight = -1;
            lastVerticalSafeHeight = -1;
            grip.setSingleLine(true);
            keyboard.setSingleLine(true);
            image.setSingleLine(true);
            more.setSingleLine(true);
            scroll.addView(keys, new FrameLayout.LayoutParams(-2, -1));
            bar.addView(grip, new LinearLayout.LayoutParams(toolbar.dp(44), -1));
            bar.addView(keyboard, new LinearLayout.LayoutParams(toolbar.dp(48), -1));
            bar.addView(image, new LinearLayout.LayoutParams(toolbar.dp(48), -1));
            bar.addView(scroll, new LinearLayout.LayoutParams(0, -1, 1));
            bar.addView(more, new LinearLayout.LayoutParams(toolbar.dp(44), -1));
        }
        rebuild();
    }

    // Fit whole short labels at the leading edge without truncating user-defined names.
    private void fitShortcutKeys(int width) {
        if (vertical) return;
        if (shortcutWidth == width) return;
        shortcutWidth = width;
        int target = toolbar.dp(48);
        int step = Math.max(target, width / Math.max(1, width / target));
        for (int i = 0; i < keys.getChildCount(); i++) {
            Button key = (Button) keys.getChildAt(i);
            key.setMinWidth(ime ? target : step);
        }
    }

    private void toggleKeyboard() {
        if (ime) callbacks.hideKeyboard();
        else callbacks.showKeyboard();
    }

    private void run(Item item) {
        if ((dialog != null && dialog.isShowing()) || !bar.isShown() || callbacks.viewOnly() || !activity.hasWindowFocus()
                || activity.isFinishing() || activity.isDestroyed()) return;
        switch (item.action) {
            case HubQuickBarModel.KEYS:
                short[] chord = new short[item.keys.length];
                for (int i = 0; i < chord.length; i++) chord[i] = (short) item.keys[i];
                callbacks.sendKeys(chord);
                break;
            case HubQuickBarModel.KEYBOARD: toggleKeyboard(); break;
            case HubQuickBarModel.CLIPBOARD: callbacks.sendClipboard(); break;
            default: callbacks.quickTransfer(item.action);
        }
    }

    private void edit() {
        bar.cancelPendingInputEvents();
        menuFocus.cancel();
        dialog = HubQuickBarEditor.show(activity, this::rebuild);
    }

    private void afterMenuDismiss(AlertDialog menu, Item item) {
        if (dialog != menu || !menu.isShowing() || !bar.isShown() || callbacks.viewOnly()) return;
        dialog = null;
        menuFocus.dismiss(menu, () -> run(item));
    }

    private void menu() {
        if (dialog != null && dialog.isShowing()) return;
        bar.cancelPendingInputEvents();
        menuFocus.cancel();
        java.util.List<Item> actions = new java.util.ArrayList<>();
        for (Item item : HubQuickBarModel.choices()) {
            if (!HubQuickBarModel.KEYS.equals(item.action) && !HubQuickBarModel.KEYBOARD.equals(item.action))
                actions.add(item);
        }
        ArrayAdapter<String> names = new ArrayAdapter<String>(HubStreamUi.context(activity),
                android.R.layout.simple_list_item_1) {
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                TextView row = (TextView) super.getView(position, recycled, parent);
                row.setCompoundDrawablesRelativeWithIntrinsicBounds(new HubControlGlyph(
                        actions.get(position).action, HubStreamUi.TEXT, toolbar.dp(22)), null, null, null);
                row.setCompoundDrawablePadding(toolbar.dp(12));
                row.setTextColor(HubStreamUi.TEXT);
                return row;
            }
        };
        for (Item item : actions) names.add(item.name);
        dialog = HubStreamUi.dialog(activity).setTitle("传输与剪贴板")
                .setAdapter(names, (d, index) -> afterMenuDismiss((AlertDialog) d, actions.get(index)))
                .setPositiveButton("分组与编辑", (d, w) -> edit())
                .setNegativeButton("取消", null).show();
    }

    private void cancelBarGesture() {
        // Cancel only the bar's touch targets; other fingers may be holding a mouse button or wheel.
        long now = SystemClock.uptimeMillis();
        MotionEvent cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0, 0, 0);
        bar.dispatchTouchEvent(cancel);
        cancel.recycle();
        bar.cancelPendingInputEvents();
    }

    HubOverlayPlacement.Box layout(HubOverlayPlacement.Box safe, boolean visible, boolean keyboardVisible,
            boolean floatingIme) {
        boolean landscape = activity.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        String dock = HubWindowLayout.landscapeDockPosition(activity);
        if (!"left".equals(dock) && !"right".equals(dock) && !"bottom".equals(dock)) dock = "left";
        boolean sideDock = landscape && ("left".equals(dock) || "right".equals(dock));
        int margin = toolbar.dp(12);
        if (sideDock && safe.height < toolbar.dp(188) + 2 * margin) sideDock = false;
        // Keep the shell inset stable while the IME changes the usable frame; only its anchor moves.
        margin = toolbar.dp(sideDock ? 12 : keyboardVisible && !floatingIme ? 0 : 8);
        boolean orientationChanged = vertical != sideDock;
        configureOrientation(sideDock);
        if (!visible || callbacks.viewOnly() || safe.width < toolbar.dp(192) + 2 * margin
                || safe.height < toolbar.dp(48) + 2 * margin) {
            menuFocus.cancel();
            if (shell.getVisibility() == View.VISIBLE) {
                cancelBarGesture();
                shell.setVisibility(View.GONE);
            }
            wasVisible = false;
            return null;
        }
        if (shell.getParent() == null) parent.addView(shell, new FrameLayout.LayoutParams(0, 0));
        HubToolbarPosition nextPosition = floatingIme ? floatingPosition
                : sideDock ? landscapePosition : position;
        if (activePosition != null && (activePosition != nextPosition || ime != keyboardVisible))
            cancelBarGesture();
        activePosition = nextPosition;
        boolean imeChanged = ime != keyboardVisible;
        if (imeChanged) {
            ime = keyboardVisible;
            shortcutWidth = -1;
            scroll.requestLayout();
            keyboard.setText(ime ? "收起" : "键盘");
        }
        int visibility = folded ? View.GONE : View.VISIBLE;
        keyboard.setVisibility(visibility);
        image.setVisibility(!folded && (vertical || safe.width >= toolbar.dp(240)) ? View.VISIBLE : View.GONE);
        scroll.setVisibility(visibility);
        verticalScroll.setVisibility(visibility);
        more.setVisibility(visibility);
        int width = vertical ? toolbar.dp(folded ? 44 : 76)
                : Math.min(safe.width - 2 * margin, toolbar.dp(folded ? 44 : 760));
        int height = vertical ? Math.min(safe.height - 2 * margin, toolbar.dp(folded ? 44 : 400))
                : toolbar.dp(48);
        int shellWidth = width + 2 * margin, shellHeight = height + 2 * margin;
        int defaultX = sideDock && "right".equals(dock) ? safe.x + safe.width - shellWidth
                : sideDock ? safe.x : safe.x + (safe.width - shellWidth) / 2;
        int edgeInset = toolbar.dp(8);
        int defaultY = sideDock ? safe.y + (safe.height - shellHeight) / 2
                : floatingIme ? safe.y + edgeInset - margin
                        : safe.y + safe.height - shellHeight + margin - edgeInset;
        boolean pinnedLandscape = landscape && sideDock && !floatingIme;
        int placedX = pinnedLandscape ? defaultX : Math.round(activePosition.anchorX(defaultX));
        int placedY = pinnedLandscape ? defaultY : Math.round(activePosition.anchorY(defaultY));
        HubOverlayPlacement.Box shellBox = HubOverlayPlacement.anchor(
                placedX, placedY, shellWidth, shellHeight, safe);
        int above = shellBox.y - safe.y, below = safe.y + safe.height - shellBox.y - shellHeight;
        if (!vertical && !folded && above < shellHeight && below < shellHeight)
            shellBox = HubOverlayPlacement.anchor(shellBox.x,
                    above >= below ? safe.y + shellHeight : safe.y + safe.height - 2 * shellHeight,
                    shellWidth, shellHeight, safe);
        FrameLayout.LayoutParams barParams = (FrameLayout.LayoutParams) bar.getLayoutParams();
        if (barParams.width != width || barParams.height != height
                || barParams.leftMargin != margin || barParams.topMargin != margin
                || barParams.rightMargin != margin || barParams.bottomMargin != margin) {
            barParams.width = width;
            barParams.height = height;
            barParams.leftMargin = barParams.rightMargin = margin;
            barParams.topMargin = barParams.bottomMargin = margin;
            barParams.gravity = Gravity.CENTER;
            bar.setLayoutParams(barParams);
        }
        toolbar.place(shell, shellBox);
        shell.setVisibility(View.VISIBLE);
        if (transferStart != null && (imeChanged || orientationChanged && keyboardVisible)) {
            if (vertical) verticalScroll.post(() -> {
                if (ime == keyboardVisible)
                    verticalScroll.scrollTo(0, keyboardVisible ? Math.max(0, transferStart.getTop()) : 0);
            });
            else scroll.post(() -> {
                if (ime == keyboardVisible)
                    scroll.scrollTo(keyboardVisible ? Math.max(0, transferStart.getLeft()) : 0, 0);
            });
        }
        if (vertical) verticalScroll.post(() -> {
            if (!vertical || !verticalScroll.isShown() || transferStart == null) return;
            int viewportHeight = verticalScroll.getHeight();
            if ((lastVerticalViewportHeight > viewportHeight || lastVerticalSafeHeight > safe.height)
                    && viewportHeight > 0)
                verticalScroll.scrollTo(0, transferStart.getTop());
            lastVerticalViewportHeight = viewportHeight;
            lastVerticalSafeHeight = safe.height;
        });
        HubOverlayPlacement.Box box = new HubOverlayPlacement.Box(
                shellBox.x + margin, shellBox.y + margin, width, height);
        if (!wasVisible) {
            wasVisible = true;
            bar.post(() -> {
                if (bar.isShown()) HubStreamFrost.sample(activity, bar, activity.getWindow(), glass);
            });
        }
        return box;
    }

    int mouseBottom(HubOverlayPlacement.Box safe, HubOverlayPlacement.Box box) {
        int bottom = safe.y + safe.height;
        int barBottom = box.y + box.height;
        int dockBottom = bottom - toolbar.dp(12);
        return !vertical && activePosition != floatingPosition
                && Math.abs(barBottom - dockBottom) <= toolbar.dp(2) ? barBottom : bottom;
    }

    void dispose() {
        menuFocus.cancel();
        if (dialog != null) dialog.dismiss();
        dialog = null;
        parent.removeView(shell);
    }
}
