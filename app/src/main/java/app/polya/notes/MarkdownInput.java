package app.polya.notes;

import android.text.SpannableStringBuilder;
import org.json.JSONArray;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class MarkdownInput {
    static final Pattern HEADING=Pattern.compile("^(#{1,6})[ \t]+");
    private static final Pattern EXPORTED_HEADING=Pattern.compile("^(#{2,7})[ \t]+");
    private static final Pattern BLOCK=Pattern.compile("^(#{1,6})[ \\t]+|^([*+-] \\[[ xX]\\] |[*+-] |>[ \\t]?)");
    private static final Pattern INLINE=Pattern.compile(
        "\\\\([\\\\*_~\u0060\\[\\]<>])|(\u0060+)([^\\n]+?)\\2|\\[([^\\]\\n]+)]\\((?:<([^>\\n]+)>|([^\\s)]+))\\)"
        +"|(?<![*_~])(\\*{1,3}|_{1,3}|~~)(?![\\s*_~])([^\\n]+?)(?<![\\s*_~])\\7(?![*_~])|<(u|mark)>([^\\n]+?)</\\9>");
    private static final Pattern FENCE=Pattern.compile("^ {0,3}(\u0060{3,}|~{3,})(?:[^\\n]*)$");

    private MarkdownInput() {}

    static CharSequence render(String input,Design design,boolean imported) {
        return render(input,design,imported,true);
    }

    static CharSequence render(String input,Design design,boolean imported,boolean startsAtLine) {
        SpannableStringBuilder text=new SpannableStringBuilder();
        JSONArray runs=new JSONArray();
        String[] lines=input.split("\n",-1);
        for (int i=0;i<lines.length;i++) {
            String line=lines[i];
            if (i>0) text.append('\n');
            Matcher fence=FENCE.matcher(line);
            if (fence.matches()) {
                String delimiter=fence.group(1);
                int end=i+1;
                for (;end<lines.length;end++) {
                    String candidate=lines[end].trim();
                    if (candidate.length()>=delimiter.length() && candidate.chars().allMatch(c -> c==delimiter.charAt(0))) break;
                }
                if (end<lines.length) {
                    int start=text.length();
                    for (int j=i+1;j<end;j++) {
                        if (j>i+1) text.append('\n');
                        text.append(lines[j]);
                    }
                    add(runs,"codeblock","",start,text.length());
                    i=end;
                    continue;
                }
            }
            if (line.matches(" {0,3}(?:-{3,}|\\*{3,}|_{3,})[ \\t]*")) {
                text.append(RichText.RULE);
                continue;
            }
            int start=text.length();
            Matcher marker=(imported && line.startsWith("####### ") ? EXPORTED_HEADING : BLOCK).matcher(line);
            String heading=null;
            if (marker.find() && (marker.group(1)==null || (i>0 || startsAtLine) && marker.end()<line.length())) {
                if (marker.group(1)!=null) {
                    int level=marker.group(1).length()-(imported ? 1 : 0);
                    heading="h"+Math.max(1,level);
                } else {
                    String prefix=marker.group(2);
                    text.append(prefix.startsWith(">") ? RichText.QUOTE :
                        prefix.toLowerCase(java.util.Locale.ROOT).contains("[x]") ? RichText.DONE :
                        prefix.contains("[ ]") ? RichText.OPEN : RichText.BULLET);
                }
                line=line.substring(marker.end());
            }
            inline(line,text,runs,0);
            if (heading!=null) add(runs,heading,"",start,text.length());
        }
        String plain=text.toString();
        if (plain.equals(input) && runs.length()==0) return null;
        if (design==null) return new Parsed(plain,runs);
        return RichText.decode(plain,runs,design);
    }

    private static void inline(String line,SpannableStringBuilder output,JSONArray runs,int depth) {
        if (depth>=6 || line.length()>8192 || line.indexOf('*')<0 && line.indexOf('_')<0 && line.indexOf('~')<0 &&
            line.indexOf('\u0060')<0 && line.indexOf('[')<0 && line.indexOf('<')<0 && line.indexOf('\\')<0) {
            output.append(line);
            return;
        }
        Matcher tokens=INLINE.matcher(line);
        int cursor=0;
        while (tokens.find()) {
            if (tokens.group(7)!=null && "_".equals(tokens.group(7)) && tokens.start()>0 &&
                Character.isLetterOrDigit(line.charAt(tokens.start()-1))) continue;
            output.append(line,cursor,tokens.start());
            int start=output.length();
            if (tokens.group(1)!=null) output.append(tokens.group(1));
            else if (tokens.group(2)!=null) {
                output.append(tokens.group(3));
                add(runs,"code","",start,output.length());
            } else if (tokens.group(4)!=null) {
                String link=tokens.group(5)!=null ? tokens.group(5) : tokens.group(6);
                if (MainActivity.webUrl(link)!=null) {
                    inline(tokens.group(4),output,runs,depth+1);
                    add(runs,"link",link,start,output.length());
                } else output.append(tokens.group());
            } else if (tokens.group(7)!=null) {
                String marker=tokens.group(7);
                inline(tokens.group(8),output,runs,depth+1);
                if (marker.equals("~~")) add(runs,"s","",start,output.length());
                else {
                    if (marker.length()>=2) add(runs,"b","",start,output.length());
                    if (marker.length()!=2) add(runs,"i","",start,output.length());
                }
            } else {
                inline(tokens.group(10),output,runs,depth+1);
                add(runs,tokens.group(9),"",start,output.length());
            }
            cursor=tokens.end();
        }
        output.append(line,cursor,line.length());
    }

    private static void add(JSONArray runs,String type,String value,int start,int end) {
        if (start<end) runs.put(new JSONArray().put(type).put(start).put(end).put(value));
    }

    static final class Parsed implements CharSequence {
        final String text;
        final JSONArray runs;
        Parsed(String text,JSONArray runs) { this.text=text; this.runs=runs; }
        @Override public int length() { return text.length(); }
        @Override public char charAt(int offset) { return text.charAt(offset); }
        @Override public CharSequence subSequence(int start,int end) { return text.subSequence(start,end); }
        @Override public String toString() { return text; }
    }
}
