package app.polya.notes;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;

final class NoteMaterial extends Drawable {
    private final boolean dark, selected, lightGallery;
    private final float radius, edgeWidth;
    private final RectF face=new RectF();
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private Shader fill, light, edge;

    NoteMaterial(boolean dark,boolean selected,float radius,float edgeWidth,boolean galleryNote) {
        this.dark=dark;
        this.selected=selected;
        this.lightGallery=galleryNote && !dark;
        this.radius=radius;
        this.edgeWidth=edgeWidth;
    }

    @Override protected void onBoundsChange(Rect bounds) {
        if (bounds.isEmpty()) return;
        face.set(bounds);
        face.inset(edgeWidth/2,edgeWidth/2);
        int[] colors=dark
            ? (selected ? new int[]{0xff353944,0xff252934,0xff22252d} : new int[]{0xff2d2f36,0xff26282e,0xff202126})
            : (selected ? new int[]{0xfff7f9fe,0xffedf0f7,0xffe8ebf2} : (lightGallery ? new int[]{0xfffdfdff,0xfff5f5f9,0xffeceef4} : new int[]{0xfffefeff,0xfff8f8fa,0xfff0f1f5}));
        fill=new LinearGradient(face.left,face.top,face.right,face.bottom,colors,new float[]{0,.49f,1},Shader.TileMode.CLAMP);
        light=new RadialGradient(face.left+face.width()*.10f,face.top,
            Math.max(1,face.width()*.84f),new int[]{dark ? 0x16dae3ff : 0xe6ffffff,0x00ffffff},
            null,Shader.TileMode.CLAMP);
        edge=new LinearGradient(0,face.top,0,face.bottom,
            dark ? new int[]{0x3ee2e8ff,0x15e2e8ff,0x1c000000} : (lightGallery ? new int[]{0xe5ffffff,0x55a4a8b6,0x63a4a8b6} : new int[]{0xfaffffff,0x21a4a8b6,0x31a4a8b6}),
            new float[]{0,.55f,1},Shader.TileMode.CLAMP);
    }

    @Override public void draw(Canvas canvas) {
        if (fill==null) return;
        paint.setStyle(Paint.Style.FILL);
        paint.setShader(fill);
        canvas.drawRoundRect(face,radius,radius,paint);
        paint.setShader(light);
        canvas.drawRoundRect(face,radius,radius,paint);
        paint.setShader(edge);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(edgeWidth);
        canvas.drawRoundRect(face,radius,radius,paint);
        paint.setShader(null);
    }

    @Override public void getOutline(Outline outline) {
        if (!getBounds().isEmpty()) outline.setRoundRect(getBounds(),radius);
    }

    @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); invalidateSelf(); }
    @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); invalidateSelf(); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
