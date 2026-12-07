package app.polya.notes;

import android.graphics.*;
import android.graphics.drawable.Drawable;

/** Optical tint, highlights and rim layered above the sampled content. */
final class GlassSurface extends Drawable {
    private final boolean dark, backdrop, primary, sheet;
    private final float radius, stroke;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF outer = new RectF(), inner = new RectF();
    private Shader tint, fallbackTint, edge, reflection;
    private int alpha = 255;

    GlassSurface(boolean dark, boolean backdrop, boolean primary, float radius, float stroke) {
        this(dark,backdrop,primary,radius,stroke,false);
    }

    GlassSurface(boolean dark, boolean backdrop, boolean primary, float radius, float stroke, boolean sheet) {
        this.sheet = sheet;
        this.dark = dark;
        this.backdrop = backdrop;
        this.primary = primary;
        this.radius = radius;
        this.stroke = stroke;
    }

    @Override protected void onBoundsChange(Rect bounds) {
        if (bounds.isEmpty()) return;
        outer.set(bounds);
        outer.inset(stroke * .5f, stroke * .5f);
        inner.set(outer);
        inner.inset(stroke, stroke);
        fallbackTint = tint(false);
        tint = backdrop ? tint(true) : fallbackTint;
        int[] rim = sheet ? (dark ? new int[]{0x32ffffff,0x15ffffff,0x20ffffff} : new int[]{0x80ffffff,0x23000000,0x27000000}) : dark && !primary ? new int[]{0x6affffff, 0x15ffffff, 0x37ffffff}
            : new int[]{0xe0ffffff, 0x23000000, 0x42000000};
        edge = new LinearGradient(outer.left, outer.top, outer.right * .55f, outer.bottom,
            rim, new float[]{0, .52f, 1}, Shader.TileMode.CLAMP);
        reflection = sheet ? null : new RadialGradient(inner.left + outer.width() * .16f, outer.top,
            Math.max(1, Math.min(outer.width() * .57f, outer.height() * 2.35f)),
            new int[]{dark && !primary ? 0x37ffffff : 0x60ffffff, 0x00ffffff}, null, Shader.TileMode.CLAMP);
    }

    private Shader tint(boolean sampled) {
        int[] fill;
        if (primary) {
            fill = dark
                ? new int[]{sampled ? 0xe6ffffff : 0xfff4f4f6, 0xffc7c7cc}
                : new int[]{sampled ? 0xeb393941 : 0xff38383f, 0xff19191e};
        } else if (sheet) {
            fill = dark ? new int[]{0xff28282c,0xff222225} : new int[]{0xfffafafd,0xffeeeef2};
        } else if (sampled) {
            fill = dark ? new int[]{0x783f3f48, 0x8c242429} : new int[]{0x79ffffff, 0x8ce7e7ec};
        } else {
            fill = dark ? new int[]{0xff303034, 0xff252528} : new int[]{0xfffefeff, 0xffeeeef2};
        }
        return new LinearGradient(0, outer.top, 0, outer.bottom, fill, null, Shader.TileMode.CLAMP);
    }

    @Override public void draw(Canvas canvas) {
        if (tint == null) return;
        paint.setAlpha(alpha);
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(canvas.isHardwareAccelerated() ? tint : fallbackTint);
        canvas.drawRoundRect(outer, radius, radius, paint);
        if (reflection!=null && !inner.isEmpty()) {
            paint.setShader(reflection);
            canvas.drawRoundRect(inner, Math.max(0, radius - stroke), Math.max(0, radius - stroke), paint);
        }
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke);
        paint.setShader(edge);
        canvas.drawRoundRect(outer, radius, radius, paint);
        paint.setShader(null);
    }

    @Override public void getOutline(Outline outline) {
        if (!getBounds().isEmpty()) outline.setRoundRect(getBounds(), radius);
    }

    @Override public void setAlpha(int alpha) { this.alpha = alpha; invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
