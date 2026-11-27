package app.polya.notes;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.os.Build;
import android.view.View;
import android.view.ViewTreeObserver;

/** Samples only the content underneath a floating control. The overlay must be outside source. */
final class GlassBackdrop extends View {
    private static final int COLUMNS = 12, ROWS = 8;
    private final View source;
    private final int ground;
    private final int[] overlayPosition = new int[2], sourcePosition = new int[2];
    private final float[] mesh = new float[2 * (COLUMNS + 1) * (ROWS + 1)];
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private Bitmap sample;
    private Canvas buffer;
    private int offsetX, offsetY;
    private boolean dirty = true;
    private final ViewTreeObserver.OnScrollChangedListener scrollListener = this::refresh;
    private final ViewTreeObserver.OnPreDrawListener positionListener = this::updatePosition;

    GlassBackdrop(Context context, View source, int ground, int blur) {
        super(context);
        this.source = source;
        this.ground = ground;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (Build.VERSION.SDK_INT >= 31) {
            setRenderEffect(RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP));
        }
    }

    void refresh() {
        dirty = true;
        invalidate();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnScrollChangedListener(scrollListener);
        getViewTreeObserver().addOnPreDrawListener(positionListener);
        refresh();
    }

    @Override protected void onDetachedFromWindow() {
        ViewTreeObserver observer = getViewTreeObserver();
        if (observer.isAlive()) {
            observer.removeOnScrollChangedListener(scrollListener);
            observer.removeOnPreDrawListener(positionListener);
        }
        super.onDetachedFromWindow();
    }

    private boolean updatePosition() {
        if (!isShown() || !source.isLaidOut()) return true;
        getLocationInWindow(overlayPosition);
        source.getLocationInWindow(sourcePosition);
        int x = sourcePosition[0] - overlayPosition[0];
        int y = sourcePosition[1] - overlayPosition[1];
        if (x != offsetX || y != offsetY) {
            offsetX = x;
            offsetY = y;
            refresh();
        }
        return true;
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        if (width <= 0 || height <= 0) return;
        sample = Bitmap.createBitmap(Math.max(1, width / 3), Math.max(1, height / 3), Bitmap.Config.ARGB_8888);
        buffer = new Canvas(sample);
        int point = 0;
        for (int row = 0; row <= ROWS; row++) {
            float v = (float) row / ROWS;
            float verticalBend = (float) Math.sin(2 * Math.PI * v) * height * .052f;
            for (int col = 0; col <= COLUMNS; col++) {
                float u = (float) col / COLUMNS;
                float horizontalBend = (float) Math.sin(2 * Math.PI * u) * height * .11f;
                mesh[point++] = u * width + horizontalBend * (1f - .78f * (float) Math.sin(Math.PI * v));
                mesh[point++] = v * height + verticalBend * (1f - .68f * (float) Math.sin(Math.PI * u));
            }
        }
        refresh();
    }

    @Override protected void onDraw(Canvas canvas) {
        if (sample == null || !canvas.isHardwareAccelerated()) return;
        if (dirty) {
            updatePosition();
            dirty = false;
            sample.eraseColor(ground);
            int save = buffer.save();
            buffer.scale((float) sample.getWidth() / getWidth(), (float) sample.getHeight() / getHeight());
            buffer.translate(offsetX, offsetY);
            source.draw(buffer);
            buffer.restoreToCount(save);
        }
        canvas.drawBitmapMesh(sample, COLUMNS, ROWS, mesh, 0, null, 0, paint);
    }
}
