package app.polya.notes;

import android.animation.ObjectAnimator;
import android.animation.StateListAnimator;
import android.animation.ValueAnimator;
import android.animation.PropertyValuesHolder;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.view.*;
import android.widget.*;

final class Design {
    static final Typeface SANS = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface MEDIUM = Typeface.create(SANS, 530, false);
    static final Typeface DISPLAY = Typeface.create(SANS, 635, false);
    static final android.view.animation.Interpolator EASE =
        new android.view.animation.PathInterpolator(.18f,.73f,.19f,1f);
    final Context context;
    final boolean dark;
    final boolean motion;
    final int background, paper, panel, text, muted, accent, line, inset, selection, highlight, onAccent, danger;
    Design(Context base, boolean dark) { this(base,dark,true); }

    Design(Context base, boolean dark, boolean motion) {
        this.motion=motion;
        context = new ContextThemeWrapper(base, dark ? R.style.AppTheme : R.style.LightControls);
        this.dark = dark;
        background = tone("#F5F5F6", "#151516"); paper = tone("#FFFFFF", "#1B1B1D");
        panel = tone("#FFFFFF", "#242426");
        text = tone("#19191C", "#F1F1F2"); muted = tone("#606065", "#ADADB3");
        accent = tone("#28282D", "#ECECEE"); line = tone("#DDDEE2", "#353538");
        inset = tone("#EAEAED", "#262629"); selection = tone("#E4E4E9", "#3A3A3F");
        highlight = tone("#D8D8D8", "#464646"); onAccent = tone("#F8F8F8", "#171717");
        danger = tone("#963E42", "#F0A2A4");
    }
    private int tone(String light, String night) { return Color.parseColor(dark ? night : light); }
    int dp(float x) { return Math.round(x * context.getResources().getDisplayMetrics().density); }
    GradientDrawable shape(int color, int radius, int border) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color); d.setCornerRadius(dp(radius));
        if (border != 0) d.setStroke(1, border);
        return d;
    }
    Drawable touch(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(dark ? 0x24ffffff : 0x15000000),
            shape(color, radius, 0), shape(Color.WHITE, radius, 0));
    }
    GradientDrawable surface(int radius,boolean selected) {
        int top=selected ? (dark ? 0xff373941 : 0xffeef0f4) : (dark ? 0xff262629 : Color.WHITE);
        int bottom=selected ? (dark ? 0xff2a2c31 : 0xffe4e7ee) : (dark ? 0xff1e1e21 : 0xfff9f9fa);
        GradientDrawable material=new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,new int[]{top,bottom});
        material.setCornerRadius(dp(radius));
        material.setStroke(1,selected ? (dark ? 0xff4b4e57 : 0xffcbd0dc) : (dark ? 0xff303033 : 0xffe6e6ea));
        return material;
    }

    Drawable noteCard(int radius,boolean selected) {
        return noteCard(radius,selected,false);
    }

    Drawable noteCard(int radius,boolean selected,boolean galleryNote) {
        return new RippleDrawable(ColorStateList.valueOf(dark ? 0x26ffffff : 0x13000000),
            new NoteMaterial(dark,selected,dp(radius),Math.max(1,dp(.7f)),galleryNote),shape(Color.WHITE,radius,0));
    }

    Glyph settingIcon(String symbol,int color) {
        float[] hsv=new float[3];
        Color.colorToHSV(color,hsv);
        int background=Color.HSVToColor(new float[]{hsv[0],hsv[1]*.50f,dark ? .26f : .93f});
        int foreground=Color.HSVToColor(new float[]{hsv[0],hsv[1]*.82f,dark ? .93f : .48f});
        Glyph icon=new Glyph(context,symbol,foreground);
        icon.scale=17;
        icon.setBackground(shape(background,8,0));
        return icon;
    }

    GlassBackdrop floatingSurface(FrameLayout container, View source, int ground, int radius, boolean primary) {
        boolean backdrop = android.os.Build.VERSION.SDK_INT >= 31;
        container.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0,0,view.getWidth(),view.getHeight(),dp(radius));
                outline.setAlpha(dark ? .48f : .25f);
            }
        });
        container.setClipToOutline(true);
        container.setElevation(dp(3));
        GlassBackdrop sample = null;
        if (backdrop) {
            sample = new GlassBackdrop(context, source, ground, dp(6));
            container.addView(sample, new FrameLayout.LayoutParams(-1, -1));
        }
        View tint = new View(context);
        tint.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tint.setBackground(new GlassSurface(dark, backdrop, primary, dp(radius), dp(1)));
        container.addView(tint, new FrameLayout.LayoutParams(-1, -1));
        return sample;
    }

    boolean animate() { return motion && ValueAnimator.areAnimatorsEnabled(); }

    void press(View view, float scale) {
        if (!animate()) return;
        StateListAnimator states = new StateListAnimator();
        states.addState(new int[]{android.R.attr.state_pressed, android.R.attr.state_enabled}, scale(view, scale, 100));
        states.addState(new int[0], scale(view, 1f, 145));
        view.setStateListAnimator(states);
    }

    private static ObjectAnimator scale(View view, float value, int duration) {
        ObjectAnimator motion = ObjectAnimator.ofPropertyValuesHolder(view,
            PropertyValuesHolder.ofFloat(View.SCALE_X, value), PropertyValuesHolder.ofFloat(View.SCALE_Y, value));
        motion.setDuration(duration);
        motion.setInterpolator(EASE);
        return motion;
    }

    TextView label(String value, float size, int color, Typeface type) {
        TextView t = new TextView(context);
        t.setText(value); t.setTextColor(color); t.setTypeface(type); t.setTextSize(size); t.setIncludeFontPadding(false);
        return t;
    }
    TextView heading(String value,float size,int color) {
        TextView t=label(value,size,color,DISPLAY);
        t.setLetterSpacing(-.031f);
        t.setLineSpacing(dp(2),1f);
        return t;
    }
    void tuneInput(EditText input) {
        input.setHighlightColor(highlight);
        GradientDrawable cursor=shape(accent,1,0);
        cursor.setSize(dp(2),dp(23));
        input.setTextCursorDrawable(cursor);
        Drawable[] handles={input.getTextSelectHandle(),input.getTextSelectHandleLeft(),input.getTextSelectHandleRight()};
        for (Drawable handle : handles) if (handle != null) handle.mutate().setTint(accent);
    }
    LinearLayout column() { LinearLayout l = new LinearLayout(context); l.setOrientation(LinearLayout.VERTICAL); return l; }
    LinearLayout row() { LinearLayout l = new LinearLayout(context); l.setGravity(Gravity.CENTER_VERTICAL); return l; }
    View rule() { View v = new View(context); v.setBackgroundColor(line); v.setLayoutParams(new LinearLayout.LayoutParams(-1, 1)); return v; }
    TextView action(String name, Runnable callback) {
        TextView button = label(name, 14, accent, MEDIUM);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(48));
        button.setPadding(dp(14), dp(9), dp(14), dp(9));
        button.setBackground(touch(Color.TRANSPARENT, 14));
        press(button, .97f);
        button.setOnClickListener(v -> callback.run());
        return button;
    }
    Glyph button(String symbol, String name, int color, Runnable action) {
        Glyph view = new Glyph(context, symbol, color);
        view.setContentDescription(name);
        view.setFocusable(true);
        view.setMinimumWidth(dp(48)); view.setMinimumHeight(dp(48));
        view.setBackground(touch(Color.TRANSPARENT, 24));
        press(view, .91f);
        view.setOnClickListener(v -> action.run());
        return view;
    }

    static final class Glyph extends View {
        final String symbol;
        final android.graphics.drawable.Drawable vector;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        int color;
        boolean drawSelectedState=true;
        float scale = 22;
        Glyph(Context context, String symbol, int color) {
            super(context); this.symbol = symbol; this.color = color;
            vector=symbol.equals("fingerprint") ? context.getDrawable(R.drawable.material_fingerprint).mutate() : null;
            if (vector!=null) { vector.setBounds(0,0,24,24); vector.setTint(color); }
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        @Override public void setContentDescription(CharSequence s) {
            super.setContentDescription(s);
            if (s != null) setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        }
        @Override protected void onMeasure(int widthSpec,int heightSpec) {
            int icon=Math.round(scale * getResources().getDisplayMetrics().density);
            setMeasuredDimension(resolveSize(Math.max(icon,getSuggestedMinimumWidth()),widthSpec),
                resolveSize(Math.max(icon,getSuggestedMinimumHeight()),heightSpec));
        }
        @Override protected void onDraw(Canvas c) {
            float s = Math.min(Math.min(getWidth(), getHeight()), scale * getResources().getDisplayMetrics().density);
            c.save();
            c.translate((getWidth()-s)/2, (getHeight()-s)/2);
            c.scale(s/24, s/24);
            p.setColor(color); p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(drawSelectedState && isSelected() ? 1.95f : 1.65f);
            p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeJoin(Paint.Join.ROUND);
            switch (symbol) {
                case "note": path(c, 6,3, 14,3, 19,8, 19,21, 5,21, 5,3, 6,3); path(c,14,3,14,8,19,8); line(c,8,12,16,12); line(c,8,16,15,16); break;
                case "folder": {
                    Path folder=new Path();
                    folder.moveTo(5.1f,5.6f); folder.lineTo(9,5.6f);
                    folder.quadTo(10,5.6f,10.75f,6.35f); folder.lineTo(12.1f,7.75f);
                    folder.lineTo(18.9f,7.75f); folder.quadTo(21.1f,7.75f,21.1f,10);
                    folder.lineTo(21.1f,17.35f); folder.quadTo(21.1f,19.6f,18.85f,19.6f);
                    folder.lineTo(5.15f,19.6f); folder.quadTo(2.9f,19.6f,2.9f,17.35f);
                    folder.lineTo(2.9f,7.8f); folder.quadTo(2.9f,5.6f,5.1f,5.6f); folder.close();
                    c.drawPath(folder,p);
                    line(c,3.5f,11.15f,20.5f,11.15f);
                    break;
                }
                case "down": path(c,6,9,12,15,18,9); break;
                case "search": c.drawCircle(10.5f,10.5f,6,p); line(c,15,15,20,20); break;
                case "edit": path(c,5,14,15.7f,3.3f,20.7f,8.3f,10,19,4,20,5,14); line(c,13.5f,5.7f,18.4f,10.6f); break;
                case "plus": line(c,12,4,12,20); line(c,4,12,20,12); break;
                case "back": path(c,13,5,6,12,13,19); line(c,6,12,21,12); break;
                case "next": path(c,9,6,15,12,9,18); break;
                case "more": p.setStyle(Paint.Style.FILL); for (int x=5;x<=19;x+=7) c.drawCircle(x,12,1.45f,p); break;
                case "settings": {
                    Path gear=new Path();
                    for (int tooth=0;tooth<8;tooth++) {
                        for (int point=0;point<4;point++) {
                            double angle=(tooth*45.0+(point==0 ? -22.5 : point==1 ? -12 : point==2 ? 12 : 22.5)-90)*Math.PI/180;
                            float radius=point==0 || point==3 ? 7.5f : 9.3f;
                            float x=12+(float)Math.cos(angle)*radius, y=12+(float)Math.sin(angle)*radius;
                            if (tooth==0 && point==0) gear.moveTo(x,y); else gear.lineTo(x,y);
                        }
                    }
                    gear.close();
                    c.drawPath(gear,p);
                    c.drawCircle(12,12,3.05f,p);
                    break;
                }
                case "eye":
                case "eye-off": {
                    Path eye=new Path();
                    eye.moveTo(2,12); eye.cubicTo(7,4,17,4,22,12); eye.cubicTo(17,20,7,20,2,12);
                    eye.close(); c.drawPath(eye,p); c.drawCircle(12,12,2.6f,p);
                    if (symbol.equals("eye-off")) line(c,4,4,20,20);
                    break;
                }
                case "fingerprint": vector.draw(c); break;
                case "external": path(c,13,4,20,4,20,11); line(c,20,4,11,13); path(c,10,5,4,5,4,20,19,20,19,14); break;
                case "heart": {
                    Path outline=new Path();
                    outline.moveTo(12,20);
                    outline.cubicTo(10,18,4,14,4,9.8f);
                    outline.cubicTo(4,5.5f,9,4.4f,12,8);
                    outline.cubicTo(15,4.4f,20,5.5f,20,9.8f);
                    outline.cubicTo(20,14,14,18,12,20);
                    c.drawPath(outline,p);
                    break;
                }
                case "calendar":
                case "week":
                    c.drawRoundRect(4,5,20,21,2,2,p); line(c,4,10,20,10);
                    line(c,8,3,8,7); line(c,16,3,16,7);
                    if ("week".equals(symbol)) { line(c,8,15,16,15); line(c,8,18,13,18); }
                    break;
                case "sun":
                    c.drawCircle(12,12,4,p);
                    for (int i=0;i<8;i++) { line(c,12,2,12,5); c.rotate(45,12,12); }
                    break;
                case "repeat":
                    path(c,19,6,6,6,4,8,4,11); path(c,16,3,19,6,16,9);
                    path(c,5,18,18,18,20,16,20,13); path(c,8,15,5,18,8,21);
                    break;
                case "clock": c.drawCircle(12,12,8,p); path(c,12,7,12,12,15,14); break;
                case "lock":
                case "unlock":
                    c.drawRoundRect(5.2f,10.3f,18.8f,21,2.1f,2.1f,p);
                    if (symbol.equals("lock")) c.drawArc(8,3,16,11,180,180,false,p);
                    else c.drawArc(8,3,16,11,180,145,false,p);
                    line(c,8,7,8,10); line(c,12,14.4f,12,16.8f); break;
                case "tag": path(c,3,5,11,5,21,15,15,21,5,11,3,5); c.drawCircle(8,9,1,p); break;
                case "pin": path(c,8,4,16,4,15,9,18,14,6,14,9,9,8,4); line(c,12,14,12,21); break;
                case "star": path(c,12,3,15,9,21,10,17,14,18,21,12,18,6,21,7,14,3,10,9,9,12,3); break;
                case "archive": c.drawRoundRect(3,4,21,8,1,1,p); path(c,5,8,5,20,19,20,19,8); line(c,10,12,14,12); break;
                case "trash": path(c,6,7,7,21,17,21,18,7); line(c,4,7,20,7); path(c,9,7,9,4,15,4,15,7); line(c,10,10,10,17); line(c,14,10,14,17); break;
                case "check": path(c,5,12,10,17,20,7); break;
                case "box": c.drawRoundRect(4,4,20,20,3,3,p); path(c,8,12,11,15,17,9); break;
                case "clip": path(c,8,14,14,8,16,8,16,10,9,17,6,17,5,15,5,12,14,3,17,3,20,6,20,10,10,20); break;
                case "image": c.drawRoundRect(3,4,21,20,2,2,p); c.drawCircle(8,9,1.5f,p); path(c,4,17,9,13,12,15,17,10,20,14); break;
                case "undo": path(c,8,5,3,10,8,14); c.drawArc(3,9,21,22,-125,210,false,p); break;
                case "redo": c.translate(24,0); c.scale(-1,1); path(c,8,5,3,10,8,14); c.drawArc(3,9,21,22,-125,210,false,p); break;
                case "close": line(c,6,6,18,18); line(c,18,6,6,18); break;
                case "grid": for (int y=4;y<=14;y+=10) for (int x=4;x<=14;x+=10) c.drawRoundRect(x,y,x+6,y+6,1,1,p); break;
                case "list": for (int y=5;y<=19;y+=7) { line(c,8,y,20,y); line(c,4,y,4.1f,y); } break;
                case "bell":
                    path(c,5,17,7,14,7,9,8,6,10,4,14,4,16,6,17,9,17,14,19,17,5,17);
                    c.drawArc(10,17,14,21,0,180,false,p); break;
                case "share": path(c,8,8,12,4,16,8); line(c,12,4,12,15); path(c,7,11,4,11,4,20,20,20,20,11,17,11); break;
                case "copy": c.drawRoundRect(8,8,20,21,2,2,p); path(c,16,5,16,3,4,3,4,16,6,16); break;
                case "download": path(c,8,11,12,15,16,11); line(c,12,4,12,15); path(c,4,15,4,20,20,20,20,15); break;
                case "text": path(c,2,17,7,6,12,17); line(c,4,13,10,13); c.drawOval(14,11,20,17,p); line(c,20,11,20,17); break;
                case "theme":
                    c.drawCircle(12,12,7,p); c.drawArc(8,5,16,19,-90,180,false,p); break;
                case "pulse":
                    path(c,2,12,6,12,9,5,13,19,16,10,18,12,22,12); break;
                case "selection":
                    c.drawCircle(12,12,8,p);
                    if (isSelected()) path(c,8,12,11,15,16,9);
                    break;
                case "select-all":
                    c.drawRoundRect(5,5,19,19,3,3,p);
                    if (isSelected()) line(c,9,12,15,12); else path(c,8,12,11,15,16,9);
                    break;
                case "bold": path(c,7,4,7,20,13,20); c.drawArc(9,12,18,20,-90,180,false,p); c.drawArc(9,4,17,12,-90,180,false,p); line(c,7,4,13,4); line(c,7,12,13,12); break;
                case "italic": line(c,11,4,18,4); line(c,6,20,13,20); line(c,9.5f,20,14.5f,4); break;
                case "underline": c.drawArc(6,5,18,16,0,180,false,p); line(c,6,4,6,10); line(c,18,4,18,10); line(c,5,20,19,20); break;
                case "strike": c.drawArc(7,4,17,12,180,225,false,p); c.drawArc(7,12,17,20,0,230,false,p); line(c,4,12,20,12); break;
                case "highlight": path(c,5,14,14,5,19,10,10,19,5,19,5,14); line(c,4,21,20,21); break;
                case "code": path(c,8,6,3,12,8,18); path(c,16,6,21,12,16,18); line(c,10,20,14,4); break;
                case "link": path(c,10,8,13,5,16,5,19,8,19,11,16,14); path(c,8,10,5,13,5,16,8,19,11,19,14,16); line(c,9,15,15,9); break;
                case "heading": line(c,5,5,5,19); line(c,15,5,15,19); line(c,5,12,15,12); line(c,18,19,21,19); break;
                case "ordered": path(c,4,6,5,5,5,9); path(c,4,12,6,12,6,14,4,16,6,16); line(c,9,7,20,7); line(c,9,14,20,14); break;
                case "quote": path(c,8,7,5,11,5,16,9,16,9,12,5,12); path(c,17,7,14,11,14,16,18,16,18,12,14,12); break;
                case "rule": line(c,4,12,20,12); break;
                case "mark": path(c,3,8,3,3,16,3,21,8,21,18,19,21,7,21,3,19); path(c,16,3,16,8,21,8); line(c,3,11,14,11); line(c,3,15,12,15); break;
                default: break;
            }
            c.restore();
        }
        private void line(Canvas c, float x, float y, float x2, float y2) { c.drawLine(x,y,x2,y2,p); }
        private void path(Canvas c, float... points) {
            Path path = new Path(); path.moveTo(points[0],points[1]);
            for (int i=2;i<points.length;i+=2) path.lineTo(points[i],points[i+1]);
            c.drawPath(path,p);
        }
    }
    private static final android.animation.TimeInterpolator SETTLE = fraction -> {
        if (fraction>=1f) return 1f;
        double t=fraction*9.0;
        return (float)(1.0-Math.exp(-t)*(Math.cos(t*.54)+Math.sin(t*.54)/.54));
    };
    void enter(View v,int offset) { enter(v,offset,.986f); }

    void enter(View v,int offset,float scale) {
        v.animate().cancel();
        if (!animate()) {
            v.setAlpha(1f); v.setTranslationY(0f); v.setScaleX(1f); v.setScaleY(1f);
            return;
        }
        v.setAlpha(.90f); v.setTranslationY(offset); v.setScaleX(scale); v.setScaleY(scale);
        v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
            .setDuration(255).setInterpolator(SETTLE).start();
    }
}
