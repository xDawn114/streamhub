package com.limelight.streamhub;

import android.app.AlertDialog;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;

/** A transient detent in the row gutter. The native list still owns clicks and scrolling. */
final class HubPresetMotion extends View {
    private final int inset;

    private HubPresetMotion(ViewGroup host, boolean streaming) {
        super(host.getContext());
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        int color = streaming ? HubStreamUi.ACCENT : HubTheme.accent(getContext());
        setBackground(HubUiKit.rounded(getContext(), color, 2));
        inset = host instanceof ListView ? HubMotion.dp(getContext(), 9) : 0;
        layout(0, 0, HubMotion.dp(getContext(), 3), HubMotion.dp(getContext(), 18));
        setAlpha(0f);
        host.getOverlay().add(this);
    }

    static void show(AlertDialog.Builder builder, boolean streaming) {
        ListView list = builder.show().getListView();
        if (HubMotion.reduced(list.getContext())) return;
        HubPresetMotion mark = new HubPresetMotion(list, streaming);
        androidx.core.view.OneShotPreDrawListener.add(list, () -> {
            if (list.isShown()) mark.snap(checked(list), null);
        });
        int slop = ViewConfiguration.get(list.getContext()).getScaledTouchSlop();
        list.setOnTouchListener(new OnTouchListener() {
            private float downX, downY;
            @Override public boolean onTouch(View view, MotionEvent event) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    downX = event.getX();
                    downY = event.getY();
                    int hit = list.pointToPosition((int) downX, (int) downY);
                    if (hit == ListView.INVALID_POSITION) mark.clear();
                    else mark.snap(list.getChildAt(hit - list.getFirstVisiblePosition()), checked(list));
                } else if (mark.getAlpha() > 0 && (action == MotionEvent.ACTION_CANCEL
                        || event.getPointerCount() > 1
                        || action == MotionEvent.ACTION_MOVE && (Math.abs(event.getY() - downY) > slop
                                || Math.abs(event.getX() - downX) > slop))) {
                    mark.clear();
                }
                return false;
            }
        });
    }

    private static View checked(ListView list) {
        return list.getChildAt(list.getCheckedItemPosition() - list.getFirstVisiblePosition());
    }

    static void attach(RadioGroup group) {
        if (HubMotion.reduced(group.getContext())) return;
        group.setWillNotDraw(false);
        HubPresetMotion mark = new HubPresetMotion(group, true);
        for (int i = 0; i < group.getChildCount(); i++) {
            RadioButton row = (RadioButton) group.getChildAt(i);
            row.setOnCheckedChangeListener((button, checked) -> {
                // Keep one checked dot while the independent gutter marker catches up.
                button.jumpDrawablesToCurrentState();
                if (checked) mark.snap(button, group.findViewById(group.getCheckedRadioButtonId()));
            });
        }
        androidx.core.view.OneShotPreDrawListener.add(group, () -> {
            if (group.isShown()) mark.snap(group.findViewById(group.getCheckedRadioButtonId()), null);
        });
    }

    private float center(View row) {
        return (row.getTop() + row.getBottom() - getHeight()) * .5f;
    }

    private void snap(View row, View previous) {
        if (row == null || row.getHeight() == 0 || !isAttachedToWindow() || HubMotion.reduced(getContext())) return;
        float x = row.getLayoutDirection() == LAYOUT_DIRECTION_RTL ? row.getRight() - inset - getWidth()
                : row.getLeft() + inset;
        float y = center(row);
        if (getAlpha() == 0f || inset != 0) {
            float start = previous == null || previous == row ? y - getHeight() / 2f : center(previous);
            // The dialog closes on click. Keep its marker near the pressed row even for a short tap.
            if (inset != 0) start = y + Math.copySign(getHeight() * .36f, start - y);
            HubMotion.glideSelection(this, x, start, false);
        }
        animate().cancel();
        setAlpha(1f);
        HubMotion.glideSelection(this, x, y, true);
        animate().alpha(0f).setStartDelay(HubMotion.STANDARD_MS).setDuration(HubMotion.FAST_MS)
                .setInterpolator(HubMotion.curve()).start();
    }

    private void clear() {
        animate().cancel();
        setAlpha(0f);
        HubMotion.glideSelection(this, 0f, 0f, false);
    }

    @Override protected void onDetachedFromWindow() {
        clear();
        super.onDetachedFromWindow();
    }
}
