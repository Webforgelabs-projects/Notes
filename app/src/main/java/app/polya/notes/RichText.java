package app.polya.notes;

import android.graphics.Typeface;
import android.text.*;
import android.text.style.*;
import org.json.*;
import java.util.*;

final class RichText {
    static final String BULLET = "• ", OPEN = "☐ ", DONE = "☑ ", QUOTE = "❯ ", RULE = "────────────";
    static final String[] TYPES = {"h1", "h2", "h3", "h4", "h5", "h6", "codeblock", "b", "i", "u", "s", "mark", "link", "code"};
    private static final Set<String> KNOWN = new HashSet<>(Arrays.asList(TYPES));

    static final class Mark extends CharacterStyle implements UpdateAppearance, UpdateLayout {
        final String kind, value;
        final int accent, highlight, code;
        Mark(String kind, String value, int accent, int highlight, int code) {
            this.kind = kind; this.value = value; this.accent = accent; this.highlight = highlight; this.code = code;
        }
        @Override public void updateDrawState(TextPaint p) {
            switch (kind) {
                case "h1": heading(p, 1.66f); break;
                case "h2": heading(p, 1.36f); break;
                case "h3": heading(p, 1.16f); break;
                case "h4": heading(p, 1.10f); break;
                case "h5": heading(p, 1.04f); break;
                case "h6": heading(p, 1.00f); break;
                case "b": font(p, Typeface.BOLD); break;
                case "i": font(p, Typeface.ITALIC); break;
                case "u": p.setUnderlineText(true); break;
                case "s": p.setStrikeThruText(true); break;
                case "mark": p.bgColor = highlight; break;
                case "link": p.setColor(accent); p.setUnderlineText(true); break;
                case "code":
                case "codeblock": p.setTypeface(Typeface.MONOSPACE); p.bgColor = code; break;
                default: break;
            }
        }
        private void heading(TextPaint p, float size) {
            p.setTextSize(p.getTextSize() * size);
            p.setTypeface(Design.DISPLAY);
            p.setElegantTextHeight(true);
        }
        private void font(TextPaint p, int flag) {
            Typeface prior = p.getTypeface();
            int style=(prior==null ? Typeface.NORMAL : prior.getStyle()) | flag;
            switch (style) {
                case Typeface.BOLD: p.setTypeface(Typeface.create(prior,Typeface.BOLD)); break;
                case Typeface.ITALIC: p.setTypeface(Typeface.create(prior,Typeface.ITALIC)); break;
                case Typeface.BOLD_ITALIC: p.setTypeface(Typeface.create(prior,Typeface.BOLD_ITALIC)); break;
                default: p.setTypeface(Typeface.create(prior,Typeface.NORMAL));
            }
        }
        Mark copy() { return new Mark(kind, value, accent, highlight, code); }
    }

    // MetricAffectingSpan is required for Android to measure headings and code using their displayed typeface.
    static final class Run extends MetricAffectingSpan {
        final Mark mark;
        Run(Mark mark) { this.mark = mark; }
        @Override public void updateDrawState(TextPaint p) { mark.updateDrawState(p); }
        @Override public void updateMeasureState(TextPaint p) { mark.updateDrawState(p); }
        Run copy() { return new Run(mark.copy()); }
    }

    static final class LineInk extends CharacterStyle implements UpdateAppearance {
        final int color;
        final boolean strike;
        LineInk(int color, boolean strike) { this.color = color; this.strike = strike; }
        @Override public void updateDrawState(TextPaint p) { p.setColor(color); if (strike) p.setStrikeThruText(true); }
    }

    static JSONArray encode(Spanned text) {
        List<Run> runs = new ArrayList<>(Arrays.asList(text.getSpans(0, text.length(), Run.class)));
        runs.sort(Comparator.comparingInt((Run r) -> text.getSpanStart(r))
            .thenComparingInt(text::getSpanEnd).thenComparing(r -> r.mark.kind).thenComparing(r -> r.mark.value));
        JSONArray result = new JSONArray();
        for (Run r : runs) {
            int a = text.getSpanStart(r), b = text.getSpanEnd(r);
            if (a >= 0 && b > a) result.put(new JSONArray().put(r.mark.kind).put(a).put(b).put(r.mark.value));
        }
        return result;
    }
    static SpannableStringBuilder decode(String body, JSONArray runs, Design d) {
        SpannableStringBuilder text = new SpannableStringBuilder(body);
        for (int i = 0; i < runs.length(); i++) {
            JSONArray row = runs.optJSONArray(i);
            if (row == null || !KNOWN.contains(row.optString(0))) continue;
            int a = row.optInt(1, -1), b = row.optInt(2, -1);
            if (a >= 0 && b > a && b <= text.length()) set(text, row.optString(0), row.optString(3), a, b, d);
        }
        decorate(text, d);
        return text;
    }
    static SpannableStringBuilder preview(String body,JSONArray runs,Design design) {
        SpannableStringBuilder text=new SpannableStringBuilder(body);
        for (int i=0;i<Math.min(160,runs.length());i++) {
            JSONArray row=runs.optJSONArray(i);
            if (row==null || !KNOWN.contains(row.optString(0))) continue;
            int start=row.optInt(1,-1), end=Math.min(body.length(),row.optInt(2,-1));
            if (start>=0 && end>start) set(text,row.optString(0),row.optString(3),start,end,design);
        }
        decorate(text,design);
        return text;
    }

    static void set(Spannable text, String kind, String value, int start, int end, Design d) {
        if (start >= end) return;
        int priority = kind.startsWith("h") || kind.equals("codeblock") ? 10 << Spanned.SPAN_PRIORITY_SHIFT : 0;
        text.setSpan(new Run(new Mark(kind, value, d.accent, d.highlight, d.inset)), start, end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE | priority);
    }
    static boolean covers(Spanned text, String kind, int a, int b) {
        for (Run r : text.getSpans(a, b, Run.class))
            if (kind.equals(r.mark.kind) && text.getSpanStart(r) <= a && text.getSpanEnd(r) >= b) return true;
        return false;
    }
    static void clear(Spannable text, String kind, int start, int end) {
        for (Run r : text.getSpans(start, end, Run.class)) {
            int a = text.getSpanStart(r), b = text.getSpanEnd(r);
            if (!kind.equals(r.mark.kind) || a >= end || b <= start) continue;
            int flags = text.getSpanFlags(r);
            text.removeSpan(r);
            if (a < start) text.setSpan(r.copy(), a, start, flags);
            if (b > end) text.setSpan(r.copy(), end, b, flags);
        }
    }
    static void extend(Spannable text, String kind, String value, int start, int end, Design d) {
        for (Run r : text.getSpans(Math.max(0, start - 1), Math.min(text.length(), end + 1), Run.class)) {
            int a = text.getSpanStart(r), b = text.getSpanEnd(r);
            if (kind.equals(r.mark.kind) && value.equals(r.mark.value) && a <= end && b >= start) {
                start = Math.min(start, a); end = Math.max(end, b);
                text.removeSpan(r);
            }
        }
        set(text, kind, value, start, end, d);
    }
    private static final class CheckBox extends ReplacementSpan {
        final boolean checked;
        final int ink, tick;
        CheckBox(boolean checked,Design d) { this.checked=checked; ink=d.accent; tick=d.onAccent; }
        @Override public int getSize(android.graphics.Paint paint,CharSequence text,int start,int end,
            android.graphics.Paint.FontMetricsInt metrics) {
            return (int)Math.ceil(paint.getTextSize()*1.08f);
        }
        @Override public void draw(android.graphics.Canvas canvas,CharSequence text,int start,int end,float x,
            int top,int y,int bottom,android.graphics.Paint paint) {
            float size=paint.getTextSize()*.78f;
            float left=x+paint.getTextSize()*.08f;
            float upper=y-paint.getTextSize()*.78f;
            int color=paint.getColor();
            float width=paint.getStrokeWidth();
            android.graphics.Paint.Style style=paint.getStyle();
            android.graphics.Paint.Cap cap=paint.getStrokeCap();
            paint.setColor(color==tick ? ink : color);
            paint.setStrokeWidth(size*.10f);
            paint.setStyle(checked ? android.graphics.Paint.Style.FILL : android.graphics.Paint.Style.STROKE);
            canvas.drawRoundRect(left,upper,left+size,upper+size,size*.24f,size*.24f,paint);
            if (checked) {
                paint.setColor(tick);
                paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
                canvas.drawLine(left+size*.25f,upper+size*.52f,left+size*.43f,upper+size*.69f,paint);
                canvas.drawLine(left+size*.43f,upper+size*.69f,left+size*.75f,upper+size*.32f,paint);
            }
            paint.setColor(color);
            paint.setStrokeWidth(width);
            paint.setStyle(style);
            paint.setStrokeCap(cap);
        }
    }

    static void decorate(Spannable text, Design d) {
        decorate(text,d,0,text.length());
    }

    static void decorate(Spannable text,Design d,int start,int end) {
        start=Math.min(start,text.length());
        end=Math.min(end,text.length());
        for (CheckBox box:text.getSpans(start,end,CheckBox.class)) text.removeSpan(box);
        for (LineInk ink : text.getSpans(start,end,LineInk.class)) text.removeSpan(ink);
        String value = text.subSequence(start,end).toString();
        for (int a = 0; a < value.length();) {
            int b = value.indexOf('\n', a);
            if (b < 0) b = value.length();
            if (value.startsWith(DONE, a)) {
                text.setSpan(new CheckBox(true,d), start+a, start+a+1, 33);
                text.setSpan(new LineInk(d.accent,false),start+a,start+a+1,33);
                if (a+2 < b) text.setSpan(new LineInk(d.muted, true), start+a+2, start+b, 33);
            }
            else if (value.startsWith(OPEN,a)) {
                text.setSpan(new CheckBox(false,d),start+a,start+a+1,33);
                text.setSpan(new LineInk(d.accent,false),start+a,start+a+1,33);
            }
            else if (value.startsWith(BULLET, a) || value.startsWith(QUOTE, a))
                text.setSpan(new LineInk(d.accent, false), start+a, start+a+1, 33);
            else if (value.startsWith(RULE, a)) text.setSpan(new LineInk(d.muted, false), start+a, start+b, 33);
            a = b + 1;
        }
    }

    static String text(NotesStore.Note n) {
        return n.title.trim().isEmpty() ? n.body : n.body.isEmpty() ? n.title : n.title+"\n\n"+n.body;
    }

    static String plain(NotesStore.Note n) {
        StringBuilder out = new StringBuilder(text(n));
        for (NotesStore.Attachment a : n.attachments) out.append("\n").append(a.name);
        return out.toString();
    }

    private static final class ExportRun {
        final String kind, value;
        final int start, end;
        ExportRun(JSONArray row) {
            kind = row.optString(0); start = row.optInt(1); end = row.optInt(2); value = row.optString(3);
        }
    }
    static String markdown(NotesStore.Note n) { return markdown(n,null); }
    static String markdown(NotesStore.Note n,java.util.function.Function<NotesStore.Attachment,String> attachmentPath) {
        StringBuilder out = new StringBuilder();
        if (!n.title.trim().isEmpty()) out.append("# ").append(escape(n.title.replace('\n',' '))).append("\n\n");
        List<ExportRun> runs = new ArrayList<>();
        for (int i = 0; i < n.styles.length(); i++) {
            JSONArray row = n.styles.optJSONArray(i);
            if (row != null) runs.add(new ExportRun(row));
        }
        String[] lines = n.body.split("\n", -1);
        boolean codeblock = false;
        int offset = 0;
        for (String line : lines) {
            final int position = offset;
            boolean code = runs.stream().anyMatch(r -> r.kind.equals("codeblock") && r.start <= position && r.end > position);
            if (code != codeblock) out.append("~~~~\n");
            codeblock = code;
            if (code) {
                out.append(line).append('\n'); offset += line.length() + 1; continue;
            }
            int start = offset;
            int end = offset + line.length();
            offset = end + 1;
            if (line.equals(RULE)) { out.append("---\n"); continue; }
            if (line.startsWith(OPEN) || line.startsWith(DONE)) {
                out.append(line.startsWith(DONE) ? "- [x] " : "- [ ] "); start += 2;
            } else if (line.startsWith(BULLET) || line.startsWith(QUOTE)) {
                out.append(line.startsWith(BULLET) ? "- " : "> "); start += 2;
            } else {
                for (ExportRun r : runs) if (r.kind.matches("h[1-6]") && r.start <= start && r.end > start) {
                    int level=r.kind.charAt(1)-'0';
                    int hashes=attachmentPath==null ? level : level+1;
                    for (int i=0;i<hashes;i++) out.append('#');
                    out.append(' ');
                    break;
                }
            }
            final int textStart = start;
            List<ExportRun> eligible = new ArrayList<>();
            for (ExportRun r : runs) if (r.start < end && r.end > textStart && !opening(r.kind).isEmpty()) eligible.add(r);
            if (eligible.isEmpty()) {
                out.append(escape(n.body.substring(start,end))).append('\n');
                continue;
            }
            eligible.sort(Comparator.comparingInt((ExportRun r) -> r.start).thenComparing((a,b) -> Integer.compare(b.end,a.end)));
            List<ExportRun> active = new ArrayList<>();
            for (int p = start; p <= end; p++) {
                ArrayList<ExportRun> desired = new ArrayList<>();
                if (p < end) for (ExportRun r : eligible) if (r.start <= p && r.end > p) desired.add(r);
                int same = 0;
                while (same < active.size() && same < desired.size() && active.get(same) == desired.get(same)) same++;
                for (int i = active.size() - 1; i >= same; i--) out.append(closing(active.get(i)));
                for (int i = same; i < desired.size(); i++) out.append(opening(desired.get(i).kind));
                if (p < end) {
                    String letter = n.body.substring(p, p+1);
                    out.append(desired.stream().anyMatch(r -> r.kind.equals("code")) ? letter : escape(letter));
                }
                active = desired;
            }
            out.append('\n');
        }
        if (codeblock) out.append("~~~~\n");
        for (NotesStore.Attachment a : n.attachments) {
            out.append("\n- ");
            if (attachmentPath!=null) out.append('[').append(escape(a.name.replace('\n',' ').replace('\r',' ')))
                .append("](").append(attachmentPath.apply(a)).append(')');
            else out.append(escape(a.name));
        }
        if (!n.tags.isEmpty()) out.append("\n\n").append(String.join(" ", n.tags.stream().map(tag -> "#" + tag).toArray(String[]::new)));
        return out.toString();
    }
    static private String escape(String s) {
        return s.replace("\\","\\\\").replace("*","\\*").replace("_","\\_").replace("`","\\`")
            .replace("[","\\[").replace("]","\\]").replace("<","&lt;").replace(">","&gt;");
    }
    static private String opening(String kind) {
        switch (kind) {
            case "b": return "**";
            case "i": return "*";
            case "u": return "<u>";
            case "s": return "~~";
            case "mark": return "<mark>";
            case "link": return "[";
            case "code": return "`";
            default: return "";
        }
    }
    static private String closing(ExportRun r) {
        switch (r.kind) {
            case "u": return "</u>";
            case "mark": return "</mark>";
            case "link": return "](<" + r.value.replace(">", "%3E") + ">)";
            default: return opening(r.kind);
        }
    }
}
