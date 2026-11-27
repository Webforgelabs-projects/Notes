package app.polya.notes;

import android.graphics.*;
import android.graphics.pdf.PdfDocument;
import android.text.*;
import android.text.style.*;
import java.io.*;

final class PdfExport {
    private static final int WIDTH=595, HEIGHT=842, MARGIN=50, TEXT_WIDTH=WIDTH-2*MARGIN;
    private PdfExport() {}
    static void write(NotesStore.Note note,File directory,Design design,OutputStream out) throws IOException {
        try { write(note,directory,design,out,null); }
        catch (IOException error) { throw error; }
        catch (Exception error) { throw new IOException(error); }
    }

    static void write(NotesStore.Note note,File directory,Design design,OutputStream out,byte[] key) throws Exception {
        SpannableStringBuilder text=new SpannableStringBuilder();
        if (!note.title.trim().isEmpty()) {
            text.append(note.title).append("\n\n");
            text.setSpan(new TypefaceSpan(Design.DISPLAY),0,note.title.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new AbsoluteSizeSpan(29),0,note.title.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        text.append(RichText.decode(note.body,note.styles,design));
        if (!note.tags.isEmpty()) text.append("\n\n#").append(String.join("  #",note.tags));
        for (NotesStore.Attachment a : note.attachments) text.append("\n\n").append(a.name);
        TextPaint ink=new TextPaint(Paint.ANTI_ALIAS_FLAG);
        ink.setTypeface(Design.SANS); ink.setTextSize(12.5f); ink.setColor(design.text);
        StaticLayout layout=StaticLayout.Builder.obtain(text,0,text.length(),ink,TEXT_WIDTH)
            .setLineSpacing(4,1).setIncludePad(true).build();
        PdfDocument doc=new PdfDocument();
        try {
            int pageNumber=1;
            for (int start=0; start<layout.getLineCount();) {
                int end=start+1;
                int y=layout.getLineTop(start);
                while (end<layout.getLineCount() && layout.getLineBottom(end)-y <= HEIGHT-2*MARGIN) end++;
                PdfDocument.Page page=doc.startPage(new PdfDocument.PageInfo.Builder(WIDTH,HEIGHT,pageNumber++).create());
                Canvas canvas=page.getCanvas();
                canvas.save();
                canvas.clipRect(MARGIN,MARGIN,WIDTH-MARGIN,MARGIN+layout.getLineTop(end)-y);
                canvas.translate(MARGIN,MARGIN-y);
                layout.draw(canvas);
                canvas.restore();
                pageNumber(canvas,pageNumber-1,design.muted);
                doc.finishPage(page);
                start=end;
            }
            for (NotesStore.Attachment attachment : note.attachments) if (attachment.mime.startsWith("image/")) {
                Bitmap image;
                byte[] clear=null;
                try {
                    File file=new File(directory,attachment.id);
                    if (key!=null) clear=Vault.openFile(file,key,attachment.id);
                    ImageDecoder.Source asset=clear==null ? ImageDecoder.createSource(file)
                        : ImageDecoder.createSource(java.nio.ByteBuffer.wrap(clear));
                    image=ImageDecoder.decodeBitmap(asset,(decoder,info,source) -> {
                        int max=Math.max(info.getSize().getWidth(),info.getSize().getHeight());
                        int sample=Math.max(1,max/1440);
                        decoder.setTargetSampleSize(sample);
                        decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                    });
                } catch (IOException e) { continue; }
                finally { Vault.forget(clear); }
                PdfDocument.Page page=doc.startPage(new PdfDocument.PageInfo.Builder(WIDTH,HEIGHT,pageNumber++).create());
                Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
                paint.setColor(design.text); paint.setTextSize(13);
                Canvas canvas=page.getCanvas();
                canvas.drawText(fit(attachment.name,paint),MARGIN,MARGIN+13,paint);
                float ratio=Math.min((float)TEXT_WIDTH/image.getWidth(),(float)(HEIGHT-2*MARGIN-30)/image.getHeight());
                float width=image.getWidth()*ratio,height=image.getHeight()*ratio, x=(WIDTH-width)/2;
                canvas.drawBitmap(image,null,new RectF(x,MARGIN+28,x+width,MARGIN+28+height),paint);
                pageNumber(canvas,pageNumber-1,design.muted);
                doc.finishPage(page);
            }
            doc.writeTo(out);
        } finally { doc.close(); }
    }
    private static String fit(String text,Paint paint) {
        int count=paint.breakText(text,true,TEXT_WIDTH,null);
        return count==text.length() ? text : text.substring(0,Math.max(0,count-2))+"…";
    }
    private static void pageNumber(Canvas canvas,int number,int color) {
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG); paint.setColor(color); paint.setTextSize(9);
        paint.setTextAlign(Paint.Align.RIGHT);
        canvas.drawText(Integer.toString(number),WIDTH-MARGIN,HEIGHT-28,paint);
    }
}
