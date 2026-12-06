package com.limelight.binding.input.touch;

/** Converts subpixel movement to scroll units without losing fractional deltas. */
public final class HighResolutionWheel {
    private float remainder;

    public short advance(float units) {
        float sum = remainder + units;
        short whole = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, (int) sum));
        remainder = Math.abs(sum) > Short.MAX_VALUE ? 0 : sum - whole;
        return whole;
    }

    public void reset() { remainder = 0; }
}
