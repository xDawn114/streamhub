package com.limelight.streamhub;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

/** Small line icons share one stroke and remain independent of font glyph coverage. */
public final class HubControlGlyph extends Drawable {
    private final String kind;
    private final int size;
    private final Path hand;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean warning;
    public HubControlGlyph(String kind, int color) {
        this(kind, color, -1);
    }
    HubControlGlyph(String kind, int color, int size) {
        this.size = size;
        hand = "gesture".equals(kind) ? pointingHand() : null;
        this.kind=kind; paint.setColor(color); paint.setStrokeWidth(1.8f);
        paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND);
    }
    private static Path pointingHand() {
        Path p = new Path();
        p.moveTo(8, 13);
        p.lineTo(8, 4);
        p.cubicTo(8, 1.4f, 11.6f, 1.4f, 11.6f, 4);
        p.lineTo(11.6f, 10);
        p.cubicTo(11.6f, 7.8f, 15, 7.8f, 15, 10);
        p.lineTo(15, 11);
        p.cubicTo(15, 9, 18.3f, 9, 18.3f, 11);
        p.lineTo(18.3f, 12);
        p.cubicTo(18.3f, 10.4f, 21.4f, 10.4f, 21.4f, 12.7f);
        p.lineTo(21.4f, 15);
        p.cubicTo(21.4f, 19, 19.2f, 22, 16, 22);
        p.lineTo(12, 22);
        p.quadTo(9, 22, 7.4f, 20);
        p.lineTo(2.8f, 14);
        p.cubicTo(1.3f, 12, 3.6f, 10.7f, 5.2f, 12);
        p.lineTo(8, 14.5f);
        p.close();
        return p;
    }

    @Override public int getIntrinsicWidth() { return size; }
    @Override public int getIntrinsicHeight() { return size; }
    public void warning(boolean value) { warning=value; invalidateSelf(); }
    @Override public void draw(Canvas canvas) {
        canvas.save(); canvas.translate(getBounds().left,getBounds().top);
        canvas.scale(getBounds().width()/24f,getBounds().height()/24f);
        paint.setStyle(Paint.Style.STROKE);
        switch(kind) {
            case "screen":
                canvas.drawRoundRect(2,4,22,17,2,2,paint);
                canvas.drawLine(12,17,12,21,paint);canvas.drawLine(7,21,17,21,paint);break;
            case "windows":
                canvas.drawRoundRect(2,7,17,21,2,2,paint);
                canvas.drawLine(7,3,21,3,paint);canvas.drawLine(21,3,21,16,paint);break;
            case "gesture":
                canvas.drawPath(hand,paint);break;
            case "trackpad":
                canvas.drawRoundRect(2,3,22,21,3,3,paint);
                canvas.drawLine(2,15,22,15,paint);canvas.drawLine(12,15,12,21,paint);break;
            case "text":
                canvas.drawLine(3,6,3,3,paint);canvas.drawLine(3,3,17,3,paint);
                canvas.drawLine(17,3,17,6,paint);canvas.drawLine(10,3,10,20,paint);
                canvas.drawLine(6,20,14,20,paint);canvas.drawLine(16,13,22,13,paint);
                canvas.drawLine(19,10,19,19,paint);break;
            case "keyboard":
                canvas.drawRoundRect(1.5f,5,22.5f,19,2,2,paint);
                for(float x=5;x<=19;x+=3.5f) {
                    canvas.drawPoint(x,9,paint);canvas.drawPoint(x,12,paint);
                }
                canvas.drawLine(8,15.5f,16,15.5f,paint);break;
            case "image":
                canvas.drawRoundRect(2,3,22,21,2.5f,2.5f,paint);
                canvas.drawCircle(8,9,1.8f,paint);
                canvas.drawLine(3,18,8,14,paint);canvas.drawLine(8,14,11,16,paint);
                canvas.drawLine(11,16,17,10,paint);canvas.drawLine(17,10,22,15,paint);break;
            case "camera":
                canvas.drawRoundRect(2,6,22,20,3,3,paint);
                canvas.drawLine(8,6,10,3,paint);canvas.drawLine(10,3,14,3,paint);
                canvas.drawLine(14,3,16,6,paint);canvas.drawCircle(12,13,4,paint);break;
            case "file":
            case "quick_save":
                if ("quick_save".equals(kind)) canvas.scale(1,-1,12,10);
                canvas.drawLine(12,3,12,16,paint);canvas.drawLine(7,8,12,3,paint);
                canvas.drawLine(17,8,12,3,paint);
                if ("quick_save".equals(kind)) canvas.scale(1,-1,12,10);
                canvas.drawLine(3,15,3,20,paint);canvas.drawLine(3,20,21,20,paint);
                canvas.drawLine(21,20,21,15,paint);break;
            case "recent":
                canvas.drawCircle(12,12,9,paint);canvas.drawLine(12,6,12,12,paint);
                canvas.drawLine(12,12,16,14,paint);break;
            case "clipboard":
            case "receive":
                canvas.drawRoundRect(8,2,16,6,1,1,paint);
                canvas.drawLine(5,4,8,4,paint);canvas.drawLine(5,4,5,21,paint);
                canvas.drawLine(5,21,17,21,paint);canvas.drawLine(16,4,19,4,paint);
                canvas.drawLine(19,4,19,8,paint);
                if ("receive".equals(kind)) canvas.scale(-1,1,16,14);
                canvas.drawLine(11,14,21,14,paint);canvas.drawLine(17,10,21,14,paint);
                canvas.drawLine(17,18,21,14,paint);break;
            case "exit":
                canvas.drawLine(5,5,19,19,paint); canvas.drawLine(19,5,5,19,paint); break;
            case "chevron":
                canvas.drawLine(9,5,16,12,paint); canvas.drawLine(16,12,9,19,paint); break;
            case "collapse":
                canvas.drawLine(5,15.5f,12,8.5f,paint); canvas.drawLine(12,8.5f,19,15.5f,paint); break;
            case "rotate":
                canvas.drawRoundRect(3,9,13,22,1.8f,1.8f,paint);
                canvas.drawArc(2,2,21,21,-109,114,false,paint);
                canvas.drawLine(17.5f,10,21,13,paint);
                canvas.drawLine(21,13,23,9,paint);break;
            case "audio":
                canvas.drawRect(3,9,7,15,paint);canvas.drawLine(7,9,12,5,paint);
                canvas.drawLine(12,5,12,19,paint);canvas.drawLine(12,19,7,15,paint);
                canvas.drawArc(10,6,22,18,-70,140,false,paint);break;
            case "watch":
                canvas.drawOval(2,6,22,18,paint);canvas.drawCircle(12,12,3,paint);break;
            case "pip":
                canvas.drawRoundRect(2,4,22,20,2,2,paint);canvas.drawRect(12,12,19,17,paint);break;
            case "fullscreen":
                canvas.drawLine(3,9,3,3,paint);canvas.drawLine(3,3,9,3,paint);canvas.drawLine(15,3,21,3,paint);canvas.drawLine(21,3,21,9,paint);
                canvas.drawLine(3,15,3,21,paint);canvas.drawLine(3,21,9,21,paint);canvas.drawLine(15,21,21,21,paint);canvas.drawLine(21,21,21,15,paint);break;
            case "diagnostics":
                canvas.drawLine(3,20,21,20,paint);canvas.drawLine(6,16,6,12,paint);
                canvas.drawLine(12,16,12,8,paint);canvas.drawLine(18,16,18,5,paint);break;
            case "mouse":
                canvas.drawRoundRect(6,2,18,22,6,6,paint);canvas.drawLine(12,3,12,9,paint);break;
            default:
                for(int x=5;x<=19;x+=7)for(int y=5;y<=19;y+=7)canvas.drawCircle(x,y,1,paint);
        }
        if(warning){paint.setStyle(Paint.Style.FILL);int old=paint.getColor();paint.setColor(HubStreamUi.WARNING);
            canvas.drawCircle(20,4,3.2f,paint);paint.setColor(old);}
        canvas.restore();
    }
    @Override public void setAlpha(int alpha){paint.setAlpha(alpha);invalidateSelf();}
    @Override public void setColorFilter(ColorFilter filter){paint.setColorFilter(filter);invalidateSelf();}
    @Override public int getOpacity(){return PixelFormat.TRANSLUCENT;}
}
