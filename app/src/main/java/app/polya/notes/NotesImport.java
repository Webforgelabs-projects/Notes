package app.polya.notes;

import android.content.ContentResolver;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.database.Cursor;
import android.webkit.MimeTypeMap;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.*;
import java.util.zip.*;
import org.json.JSONArray;

final class NotesImport {
    private static final long TOTAL_LIMIT=512L*1024*1024, TEXT_LIMIT=4L*1024*1024;
    private static final int FILES_LIMIT=4096;
    private static final Pattern LINK=Pattern.compile("(?m)^- \\[([^\\n]+?)]\\(([^\\r\\n]+)\\)[ \\t]*$");
    private static final Pattern INLINE_LINK=Pattern.compile("!?\\[([^\\r\\n\\]]*)]\\((<[^>\\r\\n]+>|[^\\s()]+)\\)");
    private static final Pattern FILENAME=Pattern.compile("(?i)\\.(md|markdown|txt)$");
    private final ContentResolver resolver;
    private final NotesArchive.Progress progress;
    private final File scratch;
    private final Set<String> folders=new TreeSet<>(), tags=new TreeSet<>(), identities=new HashSet<>(), attachments=new HashSet<>();
    private long remaining=TOTAL_LIMIT, attachmentReads=TOTAL_LIMIT;
    private final Map<String,String> assetIds=new HashMap<>();
    private ZipOutputStream output;
    private BufferedWriter manifest;
    private int count, scanned;

    private NotesImport(ContentResolver resolver,File scratch,NotesArchive.Progress progress) {
        this.resolver=resolver; this.scratch=scratch; this.progress=progress;
    }

    static int read(ContentResolver resolver,List<Uri> sources,boolean tree,File cache,NotesStore store,NotesArchive.Progress progress) throws Exception {
        if (sources.size()>FILES_LIMIT) throw new IOException("Too many files");
        File staged=File.createTempFile("graphite-import-",".zip",cache);
        try {
            NotesImport parser=new NotesImport(resolver,cache,progress);
            try (ZipOutputStream output=new ZipOutputStream(new FileOutputStream(staged))) {
                parser.output=output;
                File index=File.createTempFile("graphite-index-",".manifest",cache);
                try {
                    try (BufferedWriter writer=new BufferedWriter(new OutputStreamWriter(new FileOutputStream(index),StandardCharsets.UTF_8))) {
                        parser.manifest=writer;
                        writer.write("{\"version\":1,\"notes\":[");
                        for (Uri source:sources) {
                            if (tree) parser.readTree(source);
                            else parser.read(source);
                        }
                        writer.write("],\"folders\":");
                        writer.write(new JSONArray(parser.folders).toString());
                        writer.write(",\"tags\":"+new JSONArray(parser.tags)+"}");
                    }
                    if (parser.count==0 && parser.folders.isEmpty()) throw new IOException("No supported notes");
                    output.putNextEntry(new ZipEntry("polya.json"));
                    try (InputStream source=new FileInputStream(index)) { NotesStore.transfer(source,output,TOTAL_LIMIT); }
                    output.closeEntry();
                    output.finish();
                } finally { index.delete(); }
            }
            try (InputStream source=new FileInputStream(staged)) {
                return store.mergeBackup(source,null,null,false,progress,true,null);
            }
        } finally { staged.delete(); }
    }

    private void readTree(Uri tree) throws Exception {
        Map<String,Uri> files=new LinkedHashMap<>();
        Set<String> visited=new HashSet<>();
        collectTree(tree,DocumentsContract.getTreeDocumentId(tree),"",files,visited);
        for (Map.Entry<String,Uri> file:files.entrySet()) {
            String path=file.getKey();
            if (!FILENAME.matcher(path).find()) continue;
            int slash=path.lastIndexOf('/');
            try (InputStream input=open(file.getValue())) {
                writeNote(path.substring(slash+1),slash<0 ? "" : path.substring(0,slash),
                    readText(input),asset -> files.containsKey(asset) ? open(files.get(asset)) : null);
            }
        }
    }

    private void collectTree(Uri tree,String id,String prefix,Map<String,Uri> files,Set<String> visited) throws IOException {
        if (!visited.add(id)) throw new IOException("Repeated document directory");
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,id);
        String[] columns={Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_MIME_TYPE};
        try (Cursor cursor=resolver.query(children,columns,null,null,null)) {
            if (cursor==null) throw new IOException("Directory unavailable");
            Set<String> names=new HashSet<>();
            while (cursor.moveToNext()) {
                progress.check();
                if (++scanned>FILES_LIMIT) throw new IOException("Too many import entries");
                String name=cursor.getString(1);
                if (name==null || name.contains("/")) throw new IOException("Invalid document name");
                String path=safePath(prefix+name);
                if (!names.add(path)) throw new IOException("Duplicate document path");
                String child=cursor.getString(0);
                if (Document.MIME_TYPE_DIR.equals(cursor.getString(2))) {
                    folders.add(path);
                    collectTree(tree,child,path+"/",files,visited);
                } else {
                    files.put(path,DocumentsContract.buildDocumentUriUsingTree(tree,child));
                }
            }
        }
    }

    private interface Assets { InputStream open(String path) throws IOException; }

    private void read(Uri uri) throws Exception {
        progress.check();
        assetIds.clear();
        String name="";
        try (Cursor row=resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)) {
            if (row!=null && row.moveToFirst()) name=row.getString(0);
        }
        if (name==null) name="";
        try (BufferedInputStream input=new BufferedInputStream(open(uri))) {
            input.mark(4);
            int first=input.read(), second=input.read(), third=input.read(), fourth=input.read();
            input.reset();
            if (first=='P' && second=='K' && (third==3 && fourth==4 || third==5 && fourth==6)) readZip(input);
            else if (FILENAME.matcher(name).find()) writeNote(name,"",readText(input),null);
            else throw new IOException("Unsupported import format");
        }
    }

    private InputStream open(Uri uri) throws IOException {
        InputStream stream=resolver.openInputStream(uri);
        if (stream==null) throw new IOException("Document unavailable");
        return stream;
    }

    private void readZip(InputStream input) throws Exception {
        File archive=File.createTempFile("graphite-input-",".zip",scratch);
        try {
            try (OutputStream destination=new FileOutputStream(archive)) {
                NotesStore.transfer(checked(input),destination,TOTAL_LIMIT);
            }
            try (ZipFile zip=new ZipFile(archive)) {
                if (zip.size()>FILES_LIMIT) throw new IOException("Too many ZIP entries");
                Map<String,ZipEntry> paths=new LinkedHashMap<>();
                Map<String,Boolean> seen=new HashMap<>();
                long total=0;
                for (Enumeration<? extends ZipEntry> entries=zip.entries();entries.hasMoreElements();) {
                    progress.check();
                    ZipEntry entry=entries.nextElement();
                    if (++scanned>FILES_LIMIT) throw new IOException("Too many import entries");
                    String path=safePath(entry.getName());
                    if (seen.put(path,entry.isDirectory())!=null) throw new IOException("Duplicate ZIP path");
                    if (entry.isDirectory()) continue;
                    long plain=entry.getSize(), compressed=entry.getCompressedSize();
                    if (plain<0 || compressed<0 || plain>NotesStore.FILE_LIMIT || (total+=plain)>remaining ||
                        plain>Math.max(1_048_576L,compressed*400L)) throw new IOException("ZIP exceeds import limits");
                    paths.put(path,entry);
                }
                for (String path:seen.keySet()) {
                    for (int slash=path.indexOf('/');slash>=0;slash=path.indexOf('/',slash+1))
                        if (Boolean.FALSE.equals(seen.get(path.substring(0,slash)))) throw new IOException("Conflicting ZIP paths");
                }
                for (Map.Entry<String,ZipEntry> entry:paths.entrySet()) {
                    progress.check();
                    String path=entry.getKey();
                    if (!FILENAME.matcher(path).find()) continue;
                    int slash=path.lastIndexOf('/');
                    try (InputStream data=entry(zip,entry.getValue())) {
                        writeNote(path.substring(slash+1),slash<0 ? "" : path.substring(0,slash),readText(data),asset -> paths.containsKey(asset) ? entry(zip,paths.get(asset)) : null);
                    }
                }
            }
        } finally { archive.delete(); }
    }

    private InputStream checked(InputStream input) {
        return new FilterInputStream(input) {
            @Override public int read(byte[] data,int offset,int size) throws IOException {
                progress.check();
                return in.read(data,offset,size);
            }
        };
    }

    private InputStream entry(ZipFile zip,ZipEntry entry) throws IOException {
        return new CheckedInputStream(checked(zip.getInputStream(entry)),new CRC32()) {
            long length;
            private void count(int read) throws IOException {
                if (read<0) {
                    if (length!=entry.getSize() || getChecksum().getValue()!=entry.getCrc()) throw new IOException("Damaged ZIP entry");
                } else if ((length+=read)>entry.getSize()) throw new IOException("Invalid ZIP length");
            }
            @Override public int read(byte[] data,int offset,int size) throws IOException {
                int read=super.read(data,offset,size); count(read); return read;
            }
        };
    }

    static String safePath(String raw) throws IOException {
        if (raw.length()>1024 || raw.indexOf('\\')>=0 || raw.startsWith("/") || raw.matches("(?s).*[\\p{Cntrl}:].*"))
            throw new IOException("Unsafe ZIP path");
        String normalized=Normalizer.normalize(raw,Normalizer.Form.NFC);
        if (normalized.endsWith("/")) normalized=normalized.substring(0,normalized.length()-1);
        String[] parts=normalized.split("/",-1);
        if (parts.length>32) throw new IOException("ZIP nesting is too deep");
        for (String part:parts) {
            if (part.trim().isEmpty() || part.equals(".") || part.equals("..") || part.length()>255)
                throw new IOException("Unsafe ZIP path");
        }
        return normalized;
    }

    private String readText(InputStream input) throws Exception {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        remaining-=NotesStore.transfer(checked(input),bytes,Math.min(TEXT_LIMIT,remaining));
        byte[] data=bytes.toByteArray();
        try {
            Charset encoding=StandardCharsets.UTF_8;
            int offset=0;
            if (data.length>=3 && (data[0]&255)==239 && (data[1]&255)==187 && (data[2]&255)==191) offset=3;
            else if (data.length>=2 && (data[0]&255)==255 && (data[1]&255)==254) { offset=2; encoding=StandardCharsets.UTF_16LE; }
            else if (data.length>=2 && (data[0]&255)==254 && (data[1]&255)==255) { offset=2; encoding=StandardCharsets.UTF_16BE; }
            String text;
            try { text=encoding.newDecoder().decode(ByteBuffer.wrap(data,offset,data.length-offset)).toString(); }
            catch (CharacterCodingException error) {
                if (offset!=0) throw error;
                text=Charset.forName("windows-1252").decode(ByteBuffer.wrap(data)).toString();
            }
            if (text.indexOf(0)>=0) throw new IOException("Binary document");
            return text.replace("\r\n","\n").replace('\r','\n');
        } finally { Vault.forget(data); }
    }

    private void writeNote(String name,String folder,String body,Assets assets) throws Exception {
        NotesStore.Note note=new NotesStore.Note();
        String title=FILENAME.matcher(name).replaceFirst("");
        boolean own=body.startsWith(NotesArchive.MARKDOWN_HEADER);
        if (own) {
            body=body.substring(NotesArchive.MARKDOWN_HEADER.length());
            int line=body.indexOf("\n\n");
            if (body.startsWith("# ") && line>2) {
                title=body.substring(2,line).replaceAll("\\\\([\\\\*_`\\[\\]])","$1")
                    .replace("&lt;","<").replace("&gt;",">");
                body=body.substring(line+2);
            }
            int tagStart=body.lastIndexOf("\n\n#");
            if (tagStart>=0 && body.substring(tagStart+2).matches("#[\\p{L}\\p{N}_/-]+( #[\\p{L}\\p{N}_/-]+)*")) {
                for (String tag:body.substring(tagStart+3).split(" #")) note.tags.add(tag);
                body=body.substring(0,tagStart);
            }
        }
        android.icu.text.BreakIterator characters=android.icu.text.BreakIterator.getCharacterInstance(Locale.ROOT);
        characters.setText(title);
        int boundary=characters.next(200);
        note.title=boundary<0 ? title : title.substring(0,boundary);
        note.folder=folder;
        note.created=note.modified=0;
        if (assets!=null && !name.toLowerCase(Locale.ROOT).endsWith(".txt")) {
            Matcher links=(own ? LINK : INLINE_LINK).matcher(body);
            StringBuffer text=new StringBuffer();
            while (links.find()) {
                String path=resolve(folder,links.group(2));
                if (path.isEmpty() || FILENAME.matcher(path).find()) continue;
                String label=links.group(1).replace("\\[","[").replace("\\]","]").replace("\\\\","\\");
                String assetName=path.substring(path.lastIndexOf('/')+1);
                String id=assetId(assets,path);
                if (id==null) continue;
                String mime=MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                    MimeTypeMap.getFileExtensionFromUrl(Uri.encode(assetName)).toLowerCase(Locale.ROOT));
                if (note.attachments.stream().noneMatch(asset -> asset.id.equals(id))) {
                    note.attachments.add(new NotesStore.Attachment(id,label.trim().isEmpty() ? assetName : label,
                        mime==null ? "application/octet-stream" : mime));
                }
                if (own) links.appendReplacement(text,"");
            }
            links.appendTail(text);
            body=text.toString();
        }
        if (own && body.endsWith("\n")) body=body.substring(0,body.length()-1);
        note.body=body;
        if (!name.toLowerCase(Locale.ROOT).endsWith(".txt")) {
            CharSequence markdown=MarkdownInput.render(body,null,own);
            if (markdown instanceof MarkdownInput.Parsed) {
                MarkdownInput.Parsed parsed=(MarkdownInput.Parsed)markdown;
                note.body=parsed.text;
                note.styles=parsed.runs;
            }
        }
        note.id="00000000-0000-0000-0000-000000000000";
        note.id=UUID.nameUUIDFromBytes(MessageDigest.getInstance("SHA-256")
            .digest(note.json().toString().getBytes(StandardCharsets.UTF_8))).toString();
        if (!identities.add(note.id)) return;
        if (!folder.isEmpty()) folders.add(folder);
        tags.addAll(note.tags);
        if (count++>0) manifest.write(',');
        manifest.write(note.json().toString());
        progress.update(count,-1);
    }

    private String assetId(Assets assets,String path) throws Exception {
        if (assetIds.containsKey(path)) return assetIds.get(path);
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        try (InputStream source=assets.open(path)) {
            if (source==null) { assetIds.put(path,null); return null; }
            InputStream in=new java.security.DigestInputStream(checked(source),digest);
            attachmentReads-=NotesStore.transfer(in,new OutputStream() {
                @Override public void write(int value) {}
                @Override public void write(byte[] data,int offset,int size) {}
            },Math.min(NotesStore.FILE_LIMIT,attachmentReads));
        }
        String id=UUID.nameUUIDFromBytes(digest.digest()).toString();
        if (attachments.add(id)) {
            output.putNextEntry(new ZipEntry("files/"+id));
            try (InputStream in=assets.open(path)) {
                if (in==null) throw new IOException("Attachment unavailable");
                MessageDigest copyDigest=MessageDigest.getInstance("SHA-256");
                remaining-=NotesStore.transfer(new java.security.DigestInputStream(checked(in),copyDigest),output,Math.min(NotesStore.FILE_LIMIT,remaining));
                if (!id.equals(UUID.nameUUIDFromBytes(copyDigest.digest()).toString())) throw new IOException("Attachment changed during import");
            }
            output.closeEntry();
        }
        assetIds.put(path,id);
        return id;
    }

    private static String resolve(String folder,String link) {
        String path=Uri.decode(link);
        if (path.startsWith("<") && path.endsWith(">")) path=path.substring(1,path.length()-1);
        if (path.startsWith("/") || path.indexOf('\\')>=0 || path.contains(":")) return "";
        Deque<String> parts=new ArrayDeque<>();
        if (!folder.isEmpty()) Collections.addAll(parts,folder.split("/"));
        for (String part:path.split("/")) {
            if (part.equals(".")) continue;
            if (part.equals("..")) {
                if (parts.isEmpty()) return "";
                parts.removeLast();
            } else parts.addLast(part);
        }
        try { return safePath(String.join("/",parts)); }
        catch (IOException error) { return ""; }
    }
}
