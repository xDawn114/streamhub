package com.limelight.streamhub;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/** A native grid that reflows whole buttons instead of hiding them offscreen. */
final class HubToolbarGrid extends ViewGroup {
    private final int minimumCell, maxColumns, gap;
    private int columns = 1;

    HubToolbarGrid(Context context, int minimumCell, int maxColumns, int gap) {
        super(context);
        this.minimumCell = minimumCell;
        this.maxColumns = maxColumns;
        this.gap = gap;
    }

    @Override
    protected LayoutParams generateDefaultLayoutParams() {
        return new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED)
            width = minimumCell * maxColumns + gap * (maxColumns - 1);
        int available = Math.max(1, width - getPaddingLeft() - getPaddingRight());
        columns = Math.max(1, Math.min(maxColumns, (available + gap) / (minimumCell + gap)));
        int cell = Math.max(1, (available - gap * (columns - 1)) / columns);
        int total = getPaddingTop() + getPaddingBottom(), rowHeight = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            child.measure(
                    MeasureSpec.makeMeasureSpec(cell, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            rowHeight = Math.max(rowHeight, child.getMeasuredHeight());
            if (i % columns == columns - 1 || i == getChildCount() - 1) {
                total += rowHeight;
                if (i < getChildCount() - 1) total += gap;
                rowHeight = 0;
            }
        }
        setMeasuredDimension(resolveSize(width, widthSpec), resolveSize(total, heightSpec));
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int available = Math.max(1, right - left - getPaddingLeft() - getPaddingRight());
        int cell = Math.max(1, (available - gap * (columns - 1)) / columns);
        int y = getPaddingTop();
        for (int start = 0; start < getChildCount(); start += columns) {
            int height = 0;
            for (int i = start; i < Math.min(start + columns, getChildCount()); i++)
                height = Math.max(height, getChildAt(i).getMeasuredHeight());
            for (int i = start; i < Math.min(start + columns, getChildCount()); i++) {
                int column = i - start;
                if (getLayoutDirection() == View.LAYOUT_DIRECTION_RTL)
                    column = columns - 1 - column;
                int x = getPaddingLeft() + column * (cell + gap);
                getChildAt(i).layout(x, y, x + cell, y + height);
            }
            y += height + gap;
        }
    }
}
