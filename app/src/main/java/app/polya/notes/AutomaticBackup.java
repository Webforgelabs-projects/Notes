package app.polya.notes;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

final class AutomaticBackup {
    private static final String PREFIX="Notes-backup-";
    private static final String MIME="application/octet-stream";
    private static final long MANIFEST_LIMIT=24L*1024*1024;
    private static final long NOTE_LIMIT=8L*1024*1024-8192;
    private static final int MAX_FILES=750_000;
    private static final String DOC_ID=Document.COLUMN_DOCUMENT_ID, NAME=Document.COLUMN_DISPLAY_NAME;
    private static final String TYPE=Document.COLUMN_MIME_TYPE;
    private static final java.util.regex.Pattern MANIFEST_PATTERN=java.util.regex.Pattern.compile("commit-[0-9]{19}-[a-f0-9]{64}\\.json");
    private static final java.util.regex.Pattern ENCRYPTED=java.util.regex.Pattern.compile("secure-[0-9]{19}-[a-f0-9]{64}\\.gfb");
    private static final long SECURE_LIMIT=NotesStore.BACKUP_LIMIT+4L*1024*1024;
    private static final java.util.regex.Pattern BLOB_PATTERN=java.util.regex.Pattern.compile("blob-[a-f0-9]{64}");
    private static final java.util.regex.Pattern FOLDER_PATTERN=java.util.regex.Pattern.compile("Notes-backup-[a-f0-9-]{36}");
    private static final char[] HEX="0123456789abcdef".toCharArray();

    private AutomaticBackup() {}

    static final class DestinationConflict extends IOException {}
    static final class DamagedBackup extends IOException {}

    private interface Writer { void write(OutputStream output) throws Exception; }

    static final class Item {
        final Uri uri;
        final String type;
        Item(Uri uri,String type) { this.uri=uri; this.type=type; }
    }

    private static final class Documents {
        final Uri tree;
        final ContentResolver resolver;
        final NotesArchive.Progress progress;
        Documents(Context context,Uri tree,NotesArchive.Progress progress) {
            this.tree=tree; this.progress=progress; resolver=context.getContentResolver();
        }
        Uri root() {
            return DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree));
        }
        Map<String,Item> list(Uri directory) throws IOException {
            progress.check();
            Map<String,Item> result=new HashMap<>();
            Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,DocumentsContract.getDocumentId(directory));
            try (Cursor cursor=resolver.query(children,new String[]{DOC_ID,NAME,TYPE},null,null,null)) {
                if (cursor==null) throw new IOException("Folder unavailable");
                int count=0;
                while (cursor.moveToNext()) {
                    progress.check();
                    if (++count>MAX_FILES) throw new IOException("Directory too large");
                    String name=cursor.getString(1);
                    if (name==null || !owned(name) && !FOLDER_PATTERN.matcher(name).matches()) continue;
                    Uri uri=DocumentsContract.buildDocumentUriUsingTree(tree,cursor.getString(0));
                    if (result.put(name,new Item(uri,cursor.getString(2)))!=null) throw new IOException("Duplicate backup documents");
                }
            }
            return result;
        }
        Uri folder(Map<String,Item> rootItems,String owner) throws IOException {
            if (owner!=null) {
                String name=PREFIX+owner;
                Item item=rootItems.get(name);
                if (item==null) return create(root(),Document.MIME_TYPE_DIR,name);
                if (!Document.MIME_TYPE_DIR.equals(item.type)) throw new IOException("Backup folder unavailable");
                return item.uri;
            }
            boolean hasCommits=rootItems.keySet().stream().anyMatch(name -> MANIFEST_PATTERN.matcher(name).matches() || ENCRYPTED.matcher(name).matches());
            if (hasCommits) return root();
            Uri only=null;
            for (Map.Entry<String,Item> item:rootItems.entrySet()) {
                if (!item.getKey().startsWith(PREFIX) || !Document.MIME_TYPE_DIR.equals(item.getValue().type)) continue;
                if (only!=null) throw new DestinationConflict();
                only=item.getValue().uri;
            }
            return only==null ? root() : only;
        }
        Uri create(Uri directory,String type,String name) throws IOException {
            progress.check();
            Uri doc=DocumentsContract.createDocument(resolver,directory,type,name);
            if (doc==null) throw new IOException("Document could not be created");
            try (Cursor info=resolver.query(doc,new String[]{NAME},null,null,null)) {
                if (info!=null && info.moveToFirst() && name.equals(info.getString(0))) return doc;
            } catch (RuntimeException failure) {
                try { remove(doc); } catch (Exception ignored) {}
                throw failure;
            }
            try { remove(doc); } catch (Exception ignored) {}
            throw new IOException("Document provider does not preserve backup names");
        }
        InputStream open(Uri doc) throws IOException {
            progress.check();
            InputStream source=resolver.openInputStream(doc);
            if (source==null) throw new IOException("Document unavailable");
            return new FilterInputStream(source) {
                @Override public int read(byte[] bytes,int offset,int length) throws IOException {
                    progress.check();
                    return super.read(bytes,offset,length);
                }
            };
        }
        void remove(Uri uri) throws IOException {
            if (!DocumentsContract.deleteDocument(resolver,uri)) throw new IOException("Old data could not be removed");
        }
    }

    private static boolean owned(String name) {
        return BLOB_PATTERN.matcher(name).matches() || MANIFEST_PATTERN.matcher(name).matches() || ENCRYPTED.matcher(name).matches();
    }

    private static String hex(byte[] digest) {
        char[] encoded=new char[digest.length*2];
        for (int i=0;i<digest.length;i++) {
            encoded[2*i]=HEX[(digest[i]&255)>>>4]; encoded[2*i+1]=HEX[digest[i]&15];
        }
        return new String(encoded);
    }

    private static String digest(byte[] bytes) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static final OutputStream DISCARD=new OutputStream() {
        @Override public void write(int value) {}
        @Override public void write(byte[] bytes,int offset,int length) {}
    };

    private static String copyHash(InputStream source,OutputStream target,long limit) throws Exception {
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        NotesStore.transfer(new DigestInputStream(source,digest),target,limit);
        return hex(digest.digest());
    }

    private static final class Commit {
        final String name;
        final JSONObject root;
        final Set<String> blobs;
        Commit(String name,JSONObject root,Set<String> blobs) { this.name=name; this.root=root; this.blobs=blobs; }
    }

    private static Commit latest(Documents provider,Map<String,Item> docs) throws Exception {
        List<String> commits=new ArrayList<>();
        for (String name:docs.keySet()) if (MANIFEST_PATTERN.matcher(name).matches()) commits.add(name);
        commits.sort(Comparator.reverseOrder());
        for (String name:commits) {
            try (InputStream in=provider.open(docs.get(name).uri)) {
                ByteArrayOutputStream output=new ByteArrayOutputStream();
                String actual=copyHash(in,output,MANIFEST_LIMIT);
                if (!name.substring(27,91).equals(actual)) continue;
                JSONObject manifest=new JSONObject(output.toString("UTF-8"));
                if (manifest.getInt("format")!=1) continue;
                NotesStore.uuid(manifest.getString("owner"));
                Set<String> blobs=new HashSet<>();
                for (String section:new String[]{"notes","files","sealed"}) {
                    JSONObject index=manifest.getJSONObject(section);
                    for (Iterator<String> keys=index.keys();keys.hasNext();) {
                        String id=NotesStore.uuid(keys.next());
                        String blob=index.getString(id);
                        if (!BLOB_PATTERN.matcher(blob).matches()) throw new DamagedBackup();
                        blobs.add(blob);
                    }
                }
                if (!docs.keySet().containsAll(blobs)) continue;
                return new Commit(name,manifest,blobs);
            } catch (java.util.concurrent.CancellationException | SecurityException error) { throw error; }
            catch (org.json.JSONException | DamagedBackup ignored) { /* A partial commit never replaces a verified one. */ }
        }
        return null;
    }

    private static void writeVerified(Documents provider,Uri directory,String name,String hash,long limit,Writer writer)
        throws Exception {
        Uri target=provider.create(directory,MIME,name);
        boolean written=false;
        try {
            try (OutputStream out=provider.resolver.openOutputStream(target,"w")) {
                if (out==null) throw new IOException("Document unavailable");
                writer.write(out);
            }
            try (InputStream in=provider.open(target)) {
                if (!hash.equals(copyHash(in,DISCARD,limit))) throw new DamagedBackup();
            }
            written=true;
        } finally {
            if (!written) try { provider.remove(target); } catch (Exception ignored) {}
        }
    }

    static final class Result {
        final long revision;
        final String commit;
        final boolean written, changedDuringWrite;

        Result(long revision,String commit,boolean written,boolean changedDuringWrite) {
            this.revision=revision; this.commit=commit; this.written=written;
            this.changedDuringWrite=changedDuringWrite;
        }
    }

    static Result update(Context context,Uri tree,String owner,NotesArchive.Progress progress) throws Exception {
        return update(context,tree,owner,-1,"",progress);
    }

    static Result update(Context context,Uri tree,String owner,long lastRevision,String lastCommit,
                         NotesArchive.Progress progress) throws Exception {
        Documents provider=new Documents(context,tree,progress);
        Map<String,Item> root=provider.list(provider.root());
        Uri directory=provider.folder(root,owner);
        Map<String,Item> before=provider.list(directory);
        Commit old=latest(provider,before);
        if (old!=null && !owner.equals(old.root.getString("owner"))) throw new DestinationConflict();
        try (NotesStore store=new NotesStore(context)) {
            String profile=store.option(BackupCipher.OPTION,"");
            if (!profile.isEmpty()) return encryptedUpdate(context,provider,directory,before,store,profile,lastRevision,lastCommit,progress);
        }
        Set<String> retained=old==null ? Collections.emptySet() : old.blobs;
        cleanSnapshots(context.getCacheDir());
        File stage=new File(context.getCacheDir(),"auto-snapshot-"+UUID.randomUUID());
        if (!stage.mkdir()) throw new IOException("Cannot stage notes");
        try (NotesStore store=new NotesStore(context)) {
            long revision=store.backupRevision();
            if (old!=null && old.name.equals(lastCommit) && revision==lastRevision) {
                prune(provider,before,old);
                return new Result(revision,old.name,false,revision!=store.backupRevision());
            }
            JSONObject notes=new JSONObject(), files=new JSONObject(), sealed=new JSONObject();
            JSONObject manifest=NotesStore.object("format",1,"owner",owner,
                "metadata",store.backupMetadata(true),"notes",notes,"files",files,"sealed",sealed);
            Map<String,File> toWrite=new LinkedHashMap<>();
            long[] rows={0}, totalBytes={0};
            store.visitSnapshot(note -> {
                progress.check();
                byte[] bytes=note.json().toString().getBytes(StandardCharsets.UTF_8);
                if (bytes.length>NOTE_LIMIT) throw new IOException("Note exceeds backup size");
                totalBytes[0]+=bytes.length+1L;
                String blob="blob-"+digest(bytes);
                notes.put(note.id,blob);
                if (!retained.contains(blob) && !toWrite.containsKey(blob)) {
                    File target=new File(stage,blob);
                    try (OutputStream out=new FileOutputStream(target)) { out.write(bytes); }
                    toWrite.put(blob,target);
                }
                for (NotesStore.Attachment asset:note.attachments)
                    totalBytes[0]+=addAsset(files,old,"files",asset.id,store.files,retained,toWrite,NotesStore.FILE_LIMIT,progress);
                for (String id:note.encryptedFiles)
                    totalBytes[0]+=addAsset(sealed,old,"sealed",id,store.protectedFiles,retained,toWrite,Vault.ENCRYPTED_FILE_LIMIT,progress);
                if (totalBytes[0]>NotesStore.BACKUP_LIMIT-MANIFEST_LIMIT
                    || files.length()+sealed.length()+1>NotesStore.ENTRY_LIMIT)
                    throw new IOException("Library exceeds restore size");
                progress.update(++rows[0],-1);
            });
            if (revision!=store.backupRevision()) throw new IOException("Library changed during snapshot");
            byte[] contents=manifest.toString().getBytes(StandardCharsets.UTF_8);
            if (contents.length>MANIFEST_LIMIT) throw new IOException("Backup index too large");
            String hash=digest(contents);
            if (old!=null && old.name.substring(27,91).equals(hash)) {
                prune(provider,before,old);
                return new Result(revision,old.name,false,revision!=store.backupRevision());
            }
            int done=0;
            for (Map.Entry<String,File> entry:toWrite.entrySet()) {
                String blob=entry.getKey();
                Item interrupted=before.get(blob);
                if (interrupted!=null) {
                    try (InputStream in=provider.open(interrupted.uri)) {
                        if (blob.substring(5).equals(copyHash(in,DISCARD,Vault.ENCRYPTED_FILE_LIMIT))) {
                            progress.update(++done,toWrite.size()+1L);
                            continue;
                        }
                    }
                    provider.remove(interrupted.uri);
                }
                writeVerified(provider,directory,blob,blob.substring(5),Vault.ENCRYPTED_FILE_LIMIT,out -> {
                    try (InputStream in=checked(new FileInputStream(entry.getValue()),progress)) {
                        NotesStore.transfer(in,out,Vault.ENCRYPTED_FILE_LIMIT);
                    }
                });
                progress.update(++done,toWrite.size()+1L);
            }
            progress.check();
            long generation=generation(before);
            String name="commit-"+String.format(Locale.ROOT,"%019d",generation)+"-"+hash+".json";
            writeVerified(provider,directory,name,hash,MANIFEST_LIMIT,out -> out.write(contents));
            Map<String,Item> after=provider.list(directory);
            Commit saved=latest(provider,after);
            if (saved==null || !name.equals(saved.name)) throw new DamagedBackup();
            prune(provider,after,saved);
            progress.update(done+1L,toWrite.size()+1L);
            return new Result(revision,name,true,revision!=store.backupRevision());
        } finally {
            deleteSnapshot(stage);
        }
    }

    private static long generation(Map<String,Item> items) {
        long next=System.currentTimeMillis();
        for (String name:items.keySet()) {
            if (!MANIFEST_PATTERN.matcher(name).matches() && !ENCRYPTED.matcher(name).matches()) continue;
            try {
                long prior=Long.parseLong(name.substring(7,26));
                if (prior<Long.MAX_VALUE) next=Math.max(next,prior+1);
            } catch (NumberFormatException ignored) {}
        }
        return next;
    }

    private static Result encryptedUpdate(Context context,Documents provider,Uri directory,Map<String,Item> before,
                                          NotesStore store,String profile,long lastRevision,String lastCommit,
                                          NotesArchive.Progress progress) throws Exception {
        long revision=store.backupRevision();
        if (revision==lastRevision && ENCRYPTED.matcher(lastCommit).matches() && before.containsKey(lastCommit))
            return new Result(revision,lastCommit,false,false);
        File[] abandoned=context.getCacheDir().listFiles((folder,name) -> name.startsWith("graphite-cipher-"));
        if (abandoned!=null) for (File item:abandoned) item.delete();
        File staged=File.createTempFile("graphite-cipher-",".gfb",context.getCacheDir());
        try {
            try (OutputStream out=new FileOutputStream(staged)) { BackupCipher.write(store,out,profile,progress); }
            String hash;
            try (InputStream source=checked(new FileInputStream(staged),progress)) { hash=copyHash(source,DISCARD,SECURE_LIMIT); }
            String name="secure-"+String.format(Locale.ROOT,"%019d",generation(before))+"-"+hash+".gfb";
            writeVerified(provider,directory,name,hash,SECURE_LIMIT,out -> {
                try (InputStream source=checked(new FileInputStream(staged),progress)) {
                    NotesStore.transfer(source,out,SECURE_LIMIT);
                }
            });
            for (Map.Entry<String,Item> old:before.entrySet()) {
                if (!ENCRYPTED.matcher(old.getKey()).matches()) continue;
                try { provider.remove(old.getValue().uri); } catch (IOException ignored) {}
            }
            return new Result(revision,name,true,revision!=store.backupRevision());
        } finally { staged.delete(); }
    }

    private static void cleanSnapshots(File cache) {
        File[] abandoned=cache.listFiles((path,name) -> name.matches("auto-snapshot-[a-f0-9-]{36}")
            || name.matches("automatic-restore-[0-9]+\\.zip"));
        if (abandoned==null) return;
        for (File entry:abandoned) deleteSnapshot(entry);
    }

    private static void deleteSnapshot(File stage) {
        File[] files=stage.listFiles((path,name) -> BLOB_PATTERN.matcher(name).matches());
        if (files!=null) for (File file:files) file.delete();
        stage.delete();
    }

    private static void prune(Documents provider,Map<String,Item> docs,Commit saved) throws IOException {
        // Remove prior commit markers before deleting anything they used.
        for (String name:docs.keySet())
            if (MANIFEST_PATTERN.matcher(name).matches() && !name.equals(saved.name)) {
                provider.progress.check();
                provider.remove(docs.get(name).uri);
            }
        for (String name:docs.keySet())
            if (BLOB_PATTERN.matcher(name).matches() && !saved.blobs.contains(name)) {
                provider.progress.check();
                provider.remove(docs.get(name).uri);
            }
    }

    private static InputStream checked(InputStream input,NotesArchive.Progress progress) {
        return new FilterInputStream(input) {
            @Override public int read(byte[] bytes,int offset,int length) throws IOException {
                progress.check(); return super.read(bytes,offset,length);
            }
        };
    }

    private static long addAsset(JSONObject section,Commit old,String type,String id,File directory,
                                 Set<String> retained,Map<String,File> toWrite,long limit,NotesArchive.Progress progress) throws Exception {
        if (section.has(id)) return 0;
        File source=new File(directory,id);
        if (!source.isFile() || source.length()>limit) throw new IOException("Attachment missing or too large");
        String blob=old==null ? "" : old.root.getJSONObject(type).optString(id);
        if (!retained.contains(blob)) {
            try (InputStream in=checked(new FileInputStream(source),progress)) { blob="blob-"+copyHash(in,DISCARD,limit); }
            if (!retained.contains(blob)) toWrite.putIfAbsent(blob,source);
        }
        section.put(id,blob);
        return source.length();
    }

    static void writeRestoreZip(Context context,Uri tree,OutputStream target,NotesArchive.Progress progress) throws Exception {
        Documents provider=new Documents(context,tree,progress);
        Map<String,Item> docs=provider.list(provider.folder(provider.list(provider.root()),null));
        Commit commit=latest(provider,docs);
        ArrayList<String> secure=new ArrayList<>();
        for (String name:docs.keySet())
            if (ENCRYPTED.matcher(name).matches() && (commit==null ||
                name.substring(7,26).compareTo(commit.name.substring(7,26))>0)) secure.add(name);
        secure.sort(Comparator.reverseOrder());
        for (String name:secure) {
            String hash=name.substring(27,91);
            boolean valid;
            try (InputStream source=provider.open(docs.get(name).uri)) {
                valid=hash.equals(copyHash(source,DISCARD,SECURE_LIMIT));
            } catch (IOException unreadable) { continue; }
            if (!valid) continue;
            try (InputStream source=provider.open(docs.get(name).uri)) {
                if (!hash.equals(copyHash(source,target,SECURE_LIMIT))) throw new DamagedBackup();
            }
            return;
        }
        if (commit==null) throw new DamagedBackup();
        try (ZipOutputStream zip=new ZipOutputStream(target)) {
            JSONObject index=commit.root.getJSONObject("notes");
            long total=commit.blobs.size();
            long done=0;
            zip.putNextEntry(new ZipEntry("polya.json"));
            BufferedWriter text=new BufferedWriter(new OutputStreamWriter(zip,StandardCharsets.UTF_8));
            String metadata=commit.root.getJSONObject("metadata").toString();
            text.write(metadata.substring(0,metadata.length()-1));
            text.write(",\"notes\":[");
            boolean first=true;
            for (Iterator<String> ids=index.keys();ids.hasNext();) {
                String id=ids.next();
                ByteArrayOutputStream note=new ByteArrayOutputStream();
                readBlob(provider,docs,index.getString(id),note,NOTE_LIMIT);
                String row=note.toString("UTF-8");
                if (!id.equals(new JSONObject(row).getString("id"))) throw new DamagedBackup();
                if (!first) text.write(',');
                first=false;
                text.write(row);
                progress.update(++done,total);
            }
            text.write("]}");
            text.flush();
            zip.closeEntry();
            for (String section:new String[]{"files","sealed"}) {
                index=commit.root.getJSONObject(section);
                for (Iterator<String> ids=index.keys();ids.hasNext();) {
                    String id=ids.next();
                    zip.putNextEntry(new ZipEntry(section+"/"+id));
                    readBlob(provider,docs,index.getString(id),zip,Vault.ENCRYPTED_FILE_LIMIT);
                    zip.closeEntry();
                    progress.update(++done,total);
                }
            }
            zip.finish();
        }
    }

    private static void readBlob(Documents provider,Map<String,Item> docs,String key,OutputStream target,long limit) throws Exception {
        try (InputStream in=provider.open(docs.get(key).uri)) {
            if (!key.substring(5).equals(copyHash(in,target,limit))) throw new DamagedBackup();
        }
    }
}
