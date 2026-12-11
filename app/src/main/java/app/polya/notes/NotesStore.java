package app.polya.notes;

import static app.polya.notes.AppLanguage.t;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

final class NotesStore extends SQLiteOpenHelper {
    static final long TRASH_RETENTION=java.util.concurrent.TimeUnit.DAYS.toMillis(30);
    static final int ACTIVE = 0, ARCHIVE = 1, TRASH = 2;
    static final long FILE_LIMIT = 40L * 1024 * 1024;
    static final long BACKUP_LIMIT = 8L * 1024 * 1024 * 1024;
    private static final long MANIFEST_LIMIT = 512L * 1024 * 1024;
    static final int ENTRY_LIMIT = 250_000;
    private static final NotesArchive.Progress NO_PROGRESS=(done,total) -> {};
    final File files, protectedFiles;
    private static final String VAULT = "protectedNotePassword", SCRUB = "protectedNoteCleanup";

    static final class Attachment {
        final String id, name, mime;
        Attachment(String id, String name, String mime) {
            this.id = id; this.name = name; this.mime = mime;
        }
        JSONObject json() { return object("id", id, "name", name, "mime", mime); }
        static Attachment parse(JSONObject j) throws JSONException {
            return new Attachment(uuid(j.getString("id")), j.getString("name"), j.getString("mime"));
        }
    }

    static final class Note {
        String id = UUID.randomUUID().toString(), title = "", body = "", folder = "";
        long created = System.currentTimeMillis(), modified = created;
        long trashedAt;
        String reminder="", inheritedTag="";
        int repeat;
        String trashFolderId="";
        int state, previous, cursor;
        boolean pinned, favorite;
        JSONArray styles = new JSONArray();
        final LinkedHashSet<String> tags = new LinkedHashSet<>();
        final List<Attachment> attachments = new ArrayList<>();
        String secretRef = "", sealed = "";
        final ArrayList<String> encryptedFiles = new ArrayList<>();
        boolean locked() { return !sealed.isEmpty(); }
        boolean protectedNote() { return !secretRef.isEmpty(); }
        String label() { if (locked()) return t(R.string.ui_protected_note); return title.trim().isEmpty() ? t(R.string.ui_untitled) : title.trim(); }
        private static boolean visible(int codePoint) {
            return !Character.isWhitespace(codePoint) && !Character.isSpaceChar(codePoint) && codePoint!=0x85;
        }
        boolean newDraft;
        boolean emptyDraft() {
            if (!newDraft || protectedNote() || !attachments.isEmpty() || !reminder.isEmpty()
                || pinned || favorite || tags.stream().anyMatch(tag -> !tag.equals(inheritedTag))
                || title.codePoints().anyMatch(Note::draftCharacter)) return false;
            int start=0;
            while (start<body.length()) {
                int end=body.indexOf('\n',start);
                if (end<0) end=body.length();
                String line=body.substring(start,end);
                for (String marker : new String[]{RichText.OPEN,RichText.DONE,RichText.BULLET,RichText.QUOTE})
                    if (line.startsWith(marker) || line.equals(marker.trim())) {
                        line=line.substring(Math.min(line.length(),marker.length()));
                        break;
                    }
                if (!line.equals(RichText.RULE) && !line.matches("[0-9]+\\. [\\s\\p{Z}\\p{Cf}]*")
                    && line.codePoints().anyMatch(Note::draftCharacter)) return false;
                start=end+1;
            }
            return true;
        }

        private static boolean draftCharacter(int codePoint) {
            return visible(codePoint) && Character.getType(codePoint)!=Character.FORMAT;
        }

        boolean hasContent() { return locked() || title.codePoints().anyMatch(Note::visible) || body.codePoints().anyMatch(Note::visible) || !attachments.isEmpty() || !reminder.isEmpty() || pinned || favorite
            || tags.stream().anyMatch(tag -> !tag.equals(inheritedTag)); }
        JSONObject json() {
            if (locked()) return withTrashFolder(object("id",id,"secretRef",secretRef,"sealed",sealed,
                "encryptedFiles",new JSONArray(encryptedFiles),"folder",folder,"created",created,"modified",modified,
                "state",state,"trashedAt",trashedAt,"previous",previous,"pinned",pinned,"favorite",favorite));
            JSONArray a = new JSONArray();
            attachments.forEach(item -> a.put(item.json()));
            return withTrashFolder(object("id", id, "title", title, "body", body, "folder", folder, "created", created,
                "modified", modified, "state", state, "trashedAt", trashedAt, "previous", previous, "cursor", cursor,
                "pinned", pinned, "favorite", favorite, "styles", styles, "tags", new JSONArray(tags), "attachments", a));
        }
        private JSONObject withTrashFolder(JSONObject row) {
            if (!trashFolderId.isEmpty()) {
                try { row.put("trashFolderId",trashFolderId); }
                catch (JSONException error) { throw new IllegalStateException(error); }
            }
            if (!reminder.isEmpty()) {
                try { row.put("reminder",reminder); row.put("repeat",repeat); }
                catch (JSONException error) { throw new IllegalStateException(error); }
            }
            return row;
        }
        static Note parse(JSONObject j) throws JSONException {
            Note n = new Note();
            n.id = uuid(j.getString("id"));
            n.folder = j.optString("folder"); n.created = j.getLong("created"); n.modified = j.getLong("modified");
            n.state = j.optInt("state");
            n.reminder=n.state==TRASH ? "" : j.optString("reminder");
            n.repeat=j.optInt("repeat");
            if (!n.reminder.isEmpty()) {
                if (n.reminder.length()>40 || n.repeat<0 || n.repeat>4) throw new JSONException("Invalid reminder");
                try { java.time.LocalDateTime.parse(n.reminder); }
                catch (java.time.DateTimeException error) { throw new JSONException("Invalid reminder"); }
            }
            if (n.state==TRASH && j.has("trashFolderId")) n.trashFolderId=uuid(j.getString("trashFolderId"));
            n.trashedAt=n.state==TRASH ? Math.max(0,j.optLong("trashedAt")) : 0; n.previous = j.optInt("previous"); n.cursor = j.optInt("cursor");
            if (n.state < ACTIVE || n.state > TRASH || n.previous < ACTIVE || n.previous > ARCHIVE)
                throw new JSONException("Invalid note state");
            n.pinned = j.optBoolean("pinned"); n.favorite = j.optBoolean("favorite");
            if (j.has("sealed")) {
                n.secretRef=uuid(j.getString("secretRef"));
                n.sealed=j.getString("sealed");
                if (Vault.decode(n.sealed).length<28) throw new JSONException("Incomplete protected note");
                JSONArray ids=j.getJSONArray("encryptedFiles");
                for (int i=0;i<ids.length();i++) n.encryptedFiles.add(uuid(ids.getString(i)));
                return n;
            }
            n.title=j.getString("title"); n.body=j.getString("body");
            if (j.optJSONArray("styles") != null) n.styles = j.getJSONArray("styles");
            JSONArray tags = j.getJSONArray("tags"), attachments = j.getJSONArray("attachments");
            for (int i = 0; i < tags.length(); i++) n.tags.add(tags.getString(i));
            for (int i = 0; i < attachments.length(); i++) n.attachments.add(Attachment.parse(attachments.getJSONObject(i)));
            return n;
        }

    }

    private final Context application;

    NotesStore(Context c) {
        super(c, "polya.db", null, 4);
        application=c.getApplicationContext();
        files = new File(c.getFilesDir(), "attachments");
        if (!files.isDirectory() && !files.mkdirs()) throw new IllegalStateException("Cannot create attachment directory");
        protectedFiles=new File(c.getFilesDir(),"protected-attachments");
        if (!protectedFiles.isDirectory() && !protectedFiles.mkdirs()) throw new IllegalStateException("Cannot create encrypted attachment directory");
        // A committed change must not leave a previous plaintext copy in a WAL frame.
        setOpenParams(new SQLiteDatabase.OpenParams.Builder()
            .setJournalMode(SQLiteDatabase.JOURNAL_MODE_DELETE).setSynchronousMode(SQLiteDatabase.SYNC_MODE_FULL).build());
    }
    @Override public void onConfigure(SQLiteDatabase db) {
        try (Cursor enabled=db.rawQuery("PRAGMA secure_delete=ON",null)) {
            if (!enabled.moveToFirst() || enabled.getInt(0)!=1) throw new IllegalStateException("Secure deletion unavailable");
        }
    }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE notes (id TEXT PRIMARY KEY, payload TEXT NOT NULL, trashed_at INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX notes_trash ON notes(trashed_at) WHERE trashed_at>0");
        db.execSQL("CREATE TABLE options (name TEXT PRIMARY KEY, value TEXT NOT NULL)");
        createRestoreReceipts(db);
        createBackupRevision(db);
    }

    private void createBackupRevision(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE backup_revision (id INTEGER PRIMARY KEY CHECK(id=1), revision INTEGER NOT NULL)");
        db.execSQL("INSERT INTO backup_revision VALUES (1,0)");
        String bump=" BEGIN UPDATE backup_revision SET revision=revision+1 WHERE id=1; END";
        db.execSQL("CREATE TRIGGER revision_note_save AFTER INSERT ON notes"+bump);
        db.execSQL("CREATE TRIGGER revision_note_update AFTER UPDATE ON notes"+bump);
        db.execSQL("CREATE TRIGGER revision_note_delete AFTER DELETE ON notes"+bump);
        String options="'folders','folderIds','tags','"+VAULT+"','"+String.join("','",PORTABLE_SETTINGS)+"'";
        db.execSQL("CREATE TRIGGER revision_option_save AFTER INSERT ON options WHEN NEW.name IN ("+options+")"+bump);
        db.execSQL("CREATE TRIGGER revision_option_update AFTER UPDATE ON options WHEN NEW.name IN ("+options+")"+bump);
    }

    long backupRevision() {
        try (Cursor cursor=getReadableDatabase().rawQuery("SELECT revision FROM backup_revision WHERE id=1",null)) {
            if (!cursor.moveToFirst()) throw new IllegalStateException("Backup revision unavailable");
            return cursor.getLong(0);
        }
    }

    private void createRestoreReceipts(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE restore_receipts (source TEXT PRIMARY KEY, local_id TEXT NOT NULL, applied TEXT NOT NULL)");
        db.execSQL("CREATE INDEX restore_receipts_note ON restore_receipts(local_id)");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion<1 || oldVersion>=newVersion || newVersion!=4)
            throw new IllegalStateException("Unsupported database upgrade");
        if (oldVersion==1) addTrashDates(db);
        if (oldVersion<3) createRestoreReceipts(db);
        createBackupRevision(db);
    }

    private void addTrashDates(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE notes ADD COLUMN trashed_at INTEGER NOT NULL DEFAULT 0");
        db.execSQL("CREATE INDEX notes_trash ON notes(trashed_at) WHERE trashed_at>0");
        long migrated=System.currentTimeMillis();
        try (Cursor rows=noteQuery(db,"SELECT payload FROM notes ORDER BY id",null)) {
            while (rows.moveToNext()) {
                Note note=Note.parse(new JSONObject(rows.getString(0)));
                if (note.state==TRASH) {
                    ContentValues date=new ContentValues();
                    date.put("trashed_at",migrated);
                    db.update("notes",date,"id=?",new String[]{note.id});
                }
            }
        } catch (JSONException error) { throw new IllegalStateException(error); }
    }
    static JSONObject object(Object... entries) {
        JSONObject j = new JSONObject();
        try {
            for (int i = 0; i < entries.length; i += 2) j.put((String) entries[i], entries[i+1]);
        } catch (JSONException e) { throw new IllegalArgumentException(e); }
        return j;
    }
    static String uuid(String value) throws JSONException {
        if (!value.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) throw new JSONException("Invalid file identifier");
        return value;
    }
    private void write(SQLiteDatabase db, String table, String key, String id, String column, String value) {
        ContentValues row = new ContentValues();
        row.put(key, id); row.put(column, value);
        if (db.insertWithOnConflict(table, null, row, SQLiteDatabase.CONFLICT_REPLACE) < 0)
            throw new IllegalStateException("Write failed");
    }
    void save(Note note) {
        SQLiteDatabase db=getWritableDatabase();
        if (note.state==TRASH) {
            Note stored=readNote(db,note.id);
            if (stored==null && note.trashedAt>0)
                throw new IllegalStateException("Trashed note no longer exists");
            if (stored!=null && stored.protectedNote() && stored.state!=TRASH)
                throw new SecurityException("Protected trash transition requires authentication");
        }
        writeNote(db,note);
    }

    private void writeNote(SQLiteDatabase db,Note note) {
        if (note.protectedNote() && !note.locked())
            throw new IllegalArgumentException("An open protected note cannot be stored as text");
        if (note.state!=TRASH) {
            note.trashedAt=0;
            note.trashFolderId="";
        } else if (note.trashedAt==0) note.trashedAt=System.currentTimeMillis();
        if (note.protectedNote() || note.state==TRASH) NoteWidgets.redact(application,note.id);
        ContentValues row=new ContentValues();
        row.put("id",note.id);
        row.put("payload",note.json().toString());
        row.put("trashed_at",note.trashedAt);
        if (db.insertWithOnConflict("notes",null,row,SQLiteDatabase.CONFLICT_REPLACE)<0)
            throw new IllegalStateException("Write failed");
        if (!db.inTransaction()) NoteWidgets.refresh(application);
    }

    private Note readNote(SQLiteDatabase db,String id) {
        try (Cursor cursor=noteQuery(db,"SELECT payload,trashed_at FROM notes WHERE id=?",new String[]{id})) {
            return cursor.moveToFirst() ? readRow(cursor) : null;
        } catch (JSONException error) { throw new IllegalStateException(error); }
    }

    Note byId(String id) { return readNote(getReadableDatabase(),id); }

    List<Note> reminderNotes() throws JSONException {
        List<Note> scheduled=new ArrayList<>();
        try (Cursor rows=noteQuery(getReadableDatabase(),
            "SELECT payload,trashed_at FROM notes WHERE instr(payload,?)>0",new String[]{"\"reminder\":"})) {
            while (rows.moveToNext()) {
                Note note=readRow(rows);
                if (!note.reminder.isEmpty() && note.state!=TRASH) scheduled.add(note);
            }
        }
        return scheduled;
    }

    private Cursor noteQuery(SQLiteDatabase db,String sql,String[] arguments) {
        android.database.sqlite.SQLiteCursor rows=(android.database.sqlite.SQLiteCursor)db.rawQuery(sql,arguments);
        rows.setWindow(new android.database.CursorWindow("notes",12L*1024*1024));
        return rows;
    }

    private Note readRow(Cursor cursor) throws JSONException {
        Note note=Note.parse(new JSONObject(cursor.getString(0)));
        note.trashedAt=cursor.getLong(1);
        return note;
    }

    synchronized List<Note> moveToTrash(Collection<String> ids,byte[] key) throws Exception {
        SQLiteDatabase db=getWritableDatabase();
        ArrayList<Note> changed=new ArrayList<>();
        db.beginTransaction();
        try {
            JSONObject folders=folderIds();
            long now=System.currentTimeMillis();
            for (String id:ids) {
                Note note=readNote(db,id);
                if (note==null || note.state==TRASH) continue;
                markTrashed(note,key,folders.optString(note.folder),now);
                writeNote(db,note);
                changed.add(note);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
        return changed;
    }

    private void markTrashed(Note note,byte[] key,String folderId,long now) throws Exception {
        if (note.locked()) {
            if (key==null) throw new SecurityException("Protected note requires authentication");
            Vault.forget(Vault.open(Vault.decode(note.sealed),key,"note:"+note.secretRef));
        }
        note.previous=note.state;
        note.reminder="";
        note.repeat=0;
        note.state=TRASH;
        note.trashedAt=now;
        note.trashFolderId=folderId;
    }

    synchronized List<Note> trashFolder(String folder,byte[] key) throws Exception {
        SQLiteDatabase db=getWritableDatabase();
        List<Note> changed=new ArrayList<>();
        db.beginTransaction();
        try {
            TreeSet<String> remaining=names("folders");
            if (!remaining.remove(folder)) return changed;
            JSONObject folders=folderIds();
            String folderId=folders.optString(folder);
            long now=System.currentTimeMillis();
            // Collect IDs before writing rows so a cursor refill cannot revisit changed rows.
            List<String> affected=new ArrayList<>();
            visitSnapshot(note -> { if (folder.equalsIgnoreCase(note.folder)) affected.add(note.id); });
            for (String id:affected) {
                Note note=readNote(db,id);
                if (note.state!=TRASH) markTrashed(note,key,folderId,now);
                else if (note.trashFolderId.isEmpty()) note.trashFolderId=folderId;
                else continue;
                writeNote(db,note);
                changed.add(note);
            }
            folders.remove(folder);
            optionSave("folderIds",folders.toString());
            optionSave("folders",new JSONArray(remaining).toString());
            db.setTransactionSuccessful();
            return changed;
        } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
    }

    boolean hasPassword() { return !option(VAULT,"").isEmpty(); }

    JSONObject portablePassword() throws Exception {
        String local=option(VAULT,"");
        return local.isEmpty() ? null : Vault.deviceOpen(local);
    }

    synchronized byte[] createPassword(char[] password) throws Exception {
        if (hasPassword()) return authenticate(password);
        byte[] key=Vault.random(32);
        try {
            optionSave(VAULT,Vault.protectOnDevice(Vault.passwordWrap(password,key,Vault.newId())));
            return key;
        } catch (Exception error) {
            Vault.forget(key);
            throw error;
        }
    }

    synchronized byte[] authenticate(char[] password) throws Exception {
        JSONObject wrap=portablePassword();
        if (wrap==null) throw new IllegalStateException("Password missing");
        return Vault.passwordOpen(password,wrap);
    }

    synchronized void changePassword(char[] current,char[] replacement) throws Exception {
        JSONObject wrap=portablePassword();
        if (wrap==null) throw new IllegalStateException("Password missing");
        byte[] key=Vault.passwordOpen(current,wrap);
        try {
            String backupProfile=option(BackupCipher.OPTION,"").isEmpty() ? "" : BackupCipher.configure(replacement);
            String replacementWrap=Vault.protectOnDevice(Vault.passwordWrap(replacement,key,wrap.getString("id")));
            SQLiteDatabase db=getWritableDatabase();
            db.beginTransaction();
            try {
                optionSave(VAULT,replacementWrap);
                optionSave(BackupCipher.OPTION,backupProfile);
                optionSave(BiometricVault.OPTION,"");
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
        } finally { Vault.forget(key); }
    }

    synchronized void setBackupEncryption(char[] password,boolean enabled) throws Exception {
        String initial=null;
        if (enabled && !hasPassword()) {
            byte[] key=Vault.random(32);
            try { initial=Vault.protectOnDevice(Vault.passwordWrap(password,key,Vault.newId())); }
            finally { Vault.forget(key); }
        } else Vault.forget(authenticate(password));
        String profile=enabled ? BackupCipher.configure(password) : "";
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            if (initial!=null) optionSave(VAULT,initial);
            optionSave(BackupCipher.OPTION,profile);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
    }

    Note sealNote(Note note,byte[] key) throws Exception {
        Note stub=new Note();
        copyPublic(note,stub);
        stub.secretRef=note.secretRef;
        for (Attachment a:note.attachments) stub.encryptedFiles.add(a.id);
        byte[] text=note.json().toString().getBytes(StandardCharsets.UTF_8);
        try { stub.sealed=Vault.encode(Vault.seal(text,key,"note:"+stub.secretRef)); }
        finally { Vault.forget(text); }
        return stub;
    }

    Note openNote(Note stub,byte[] key) throws Exception {
        byte[] text=Vault.open(Vault.decode(stub.sealed),key,"note:"+stub.secretRef);
        try {
            Note note=Note.parse(new JSONObject(new String(text,StandardCharsets.UTF_8)));
            ArrayList<String> ids=new ArrayList<>();
            for (Attachment a:note.attachments) ids.add(a.id);
            if (!ids.equals(stub.encryptedFiles)) throw new IOException("Encrypted attachment index does not match");
            copyPublic(stub,note);
            note.secretRef=stub.secretRef;
            return note;
        } finally { Vault.forget(text); }
    }

    private static void copyPublic(Note from,Note to) {
        to.id=from.id; to.folder=from.folder; to.created=from.created; to.modified=from.modified;
        to.reminder=from.reminder; to.repeat=from.repeat;
        to.state=from.state; to.trashedAt=from.trashedAt; to.trashFolderId=from.trashFolderId; to.previous=from.previous; to.pinned=from.pinned; to.favorite=from.favorite;
    }

    synchronized Note protectNote(Note source,byte[] key) throws Exception {
        SQLiteDatabase database=getWritableDatabase();
        File oldWal=new File(database.getPath()+"-wal");
        if (database.isWriteAheadLoggingEnabled() || oldWal.length()>0)
            throw new IOException("Database could not leave write-ahead logging");
        Note draft=Note.parse(source.json());
        draft.secretRef=Vault.newId();
        ArrayList<File> staged=new ArrayList<>();
        boolean success=false;
        try {
            for (int i=0;i<draft.attachments.size();i++) {
                Attachment a=draft.attachments.get(i);
                String id=Vault.newId();
                File target=new File(protectedFiles,id);
                staged.add(target);
                Vault.sealFile(new File(files,a.id),target,key,id);
                draft.attachments.set(i,new Attachment(id,a.name,a.mime));
            }
            Note stub=sealNote(draft,key);
            SQLiteDatabase db=getWritableDatabase();
            db.beginTransaction();
            try {
                String pending=option(SCRUB,"");
                JSONArray cleanup=pending.isEmpty() ? new JSONArray() : new JSONArray(pending);
                for (Attachment a:source.attachments) cleanup.put(a.id);
                optionSave(SCRUB,cleanup.toString());
                save(stub);
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
            success=true;
            return stub;
        } finally { if (!success) for (File f:staged) f.delete(); }
    }

    boolean attachmentQuarantined(String id) throws JSONException {
        String pending=option(SCRUB,"");
        if (pending.isEmpty()) return false;
        JSONArray ids=new JSONArray(pending);
        for (int i=0;i<ids.length();i++) if (id.equals(ids.getString(i))) {
            for (Note note:load()) for (Attachment asset:note.attachments) if (id.equals(asset.id)) return false;
            return true;
        }
        return false;
    }

    synchronized void recoverPrivacy() throws Exception {
        String pending=option(SCRUB,"");
        if (pending.isEmpty()) return;
        JSONArray ids=new JSONArray(pending);
        Set<String> inUse=new HashSet<>();
        for (Note note:load()) for (Attachment a:note.attachments) inUse.add(a.id);
        for (int i=0;i<ids.length();i++) {
            String id=uuid(ids.getString(i));
            if (inUse.contains(id)) continue;
            File file=new File(files,id);
            if (!file.isFile()) continue;
            try (RandomAccessFile bytes=new RandomAccessFile(file,"rw")) {
                byte[] empty=new byte[32768];
                for (long left=bytes.length();left>0;left-=empty.length)
                    bytes.write(empty,0,(int)Math.min(left,empty.length));
                bytes.getFD().sync();
            }
            if (!file.delete()) throw new IOException("Could not remove superseded attachment");
        }
        if (!Boolean.parseBoolean(option("privacyCompacted","false"))) {
            getWritableDatabase().execSQL("VACUUM");
            optionSave("privacyCompacted","true");
        }
        optionSave(SCRUB,"");
    }

    synchronized Note unprotectNote(Note stub,byte[] key) throws Exception {
        Note note=openNote(stub,key);
        ArrayList<File> staged=new ArrayList<>();
        boolean success=false;
        try {
            for (int i=0;i<note.attachments.size();i++) {
                Attachment a=note.attachments.get(i);
                String id=Vault.newId();
                File target=new File(files,id);
                staged.add(target);
                byte[] contents=Vault.openFile(new File(protectedFiles,a.id),key,a.id);
                try (FileOutputStream out=new FileOutputStream(target)) {
                    out.write(contents);
                    out.getFD().sync();
                } finally { Vault.forget(contents); }
                note.attachments.set(i,new Attachment(id,a.name,a.mime));
            }
            note.secretRef="";
            save(note);
            success=true;
            try { cleanEncrypted(stub.encryptedFiles); }
            catch (RuntimeException ignored) { /* Orphaned ciphertext does not affect the note. */ }
            return note;
        } finally { if (!success) for (File f:staged) f.delete(); }
    }

    synchronized Note addProtectedAttachment(Note stub,InputStream input,String name,String mime,byte[] key) throws Exception {
        String id=Vault.newId();
        File target=new File(protectedFiles,id);
        boolean success=false;
        try (InputStream in=input) {
            Note opened=openNote(stub,key);
            Vault.sealStream(in,target,key,id);
            opened.attachments.add(new Attachment(id,name,mime));
            opened.modified=System.currentTimeMillis();
            Note encrypted=sealNote(opened,key);
            save(encrypted);
            success=true;
            return encrypted;
        } finally { if (!success) target.delete(); }
    }

    synchronized void cleanEncrypted(Collection<String> ids) {
        if (ids.isEmpty()) return;
        Set<String> unused=new HashSet<>(ids);
        visitNotes(note -> unused.removeAll(note.encryptedFiles));
        for (String id:unused) new File(protectedFiles,id).delete();
    }
    void saveAll(Collection<Note> notes) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (Note n : notes) save(n);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
    }
    void remove(Collection<Note> notes,byte[] key) throws Exception {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (Note n : notes) {
                Note stored=readNote(db,n.id);
                if (stored!=null && stored.protectedNote()) {
                    if (stored.state!=TRASH || key==null) throw new SecurityException("Protected deletion requires authorization");
                    openNote(stored,key);
                }
                deleteNote(db,n.id);
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
    }
    private void deleteNote(SQLiteDatabase db,String id) {
        db.delete("restore_receipts","local_id=?",new String[]{id});
        NoteWidgets.redact(application,id);
        db.delete("notes","id=?",new String[]{id});
    }

    synchronized List<Note> restoreTrash(Collection<String> ids,long now) {
        List<Note> restored=new ArrayList<>();
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            JSONObject folders=folderIds();
            for (String id:ids) {
                Note note=readNote(db,id);
                if (note==null || note.state!=TRASH || note.trashedAt<=now-TRASH_RETENTION) continue;
                note.folder=restoreFolder(note,folders);
                note.state=note.previous;
                writeNote(db,note);
                restored.add(note);
            }
            db.setTransactionSuccessful();
        } catch (JSONException error) { throw new IllegalStateException(error); }
        finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
        return restored;
    }

    private String restoreFolder(Note note,JSONObject folders) {
        for (Iterator<String> names=folders.keys();names.hasNext();) {
            String folder=names.next();
            if (note.trashFolderId.isEmpty() ? folder.equalsIgnoreCase(note.folder)
                    : note.trashFolderId.equals(folders.optString(folder))) return folder;
        }
        return "";
    }

    synchronized Set<String> pruneTrash(long now) throws JSONException {
        Set<String> removed=new LinkedHashSet<>();
        Set<String> sealed=new LinkedHashSet<>();
        List<Attachment> plain=new ArrayList<>();
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            String cutoff=Long.toString(now-TRASH_RETENTION);
            try (Cursor rows=noteQuery(db,"SELECT payload,trashed_at FROM notes WHERE trashed_at>0 AND trashed_at<=?",new String[]{cutoff})) {
                while (rows.moveToNext()) {
                    Note note=readRow(rows);
                    if (note.state!=TRASH) continue;
                    removed.add(note.id);
                    sealed.addAll(note.encryptedFiles);
                    plain.addAll(note.attachments);
                }
            }
            for (String id:removed) deleteNote(db,id);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
        cleanFiles(plain);
        cleanEncrypted(sealed);
        return removed;
    }

    ArrayList<Note> load() {
        ArrayList<Note> result = new ArrayList<>();
        try (Cursor c = noteQuery(getReadableDatabase(),"SELECT payload,trashed_at FROM notes",null)) {
            while (c.moveToNext()) result.add(readRow(c));
        } catch (JSONException e) { throw new IllegalStateException(e); }
        return result;
    }
    private void visitNotes(java.util.function.Consumer<Note> visitor) {
        try (Cursor rows=noteQuery(getReadableDatabase(),"SELECT payload,trashed_at FROM notes",null)) {
            while (rows.moveToNext()) visitor.accept(readRow(rows));
        } catch (JSONException error) { throw new IllegalStateException(error); }
    }
    String option(String key, String fallback) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT value FROM options WHERE name=?", new String[]{key})) {
            return c.moveToFirst() ? c.getString(0) : fallback;
        }
    }
    void optionSave(String key, String value) { write(getWritableDatabase(), "options", "name", key, "value", value); }
    TreeSet<String> names(String key) {
        TreeSet<String> result = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        try {
            JSONArray array = new JSONArray(option(key, "[]"));
            for (int i = 0; i < array.length(); i++) result.add(array.getString(i));
        } catch (JSONException e) { throw new IllegalStateException(e); }
        return result;
    }
    void namesSave(String key, Collection<String> names, Collection<Note> adjusted) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            optionSave(key, new JSONArray(names).toString());
            for (Note n : adjusted) save(n);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
    }
    interface SnapshotVisitor { void accept(Note note) throws Exception; }

    void visitSnapshot(SnapshotVisitor visitor) throws Exception {
        SQLiteDatabase db=getReadableDatabase();
        try (Cursor rows=noteQuery(db,"SELECT payload,trashed_at FROM notes ORDER BY id",null)) {
            while (rows.moveToNext()) visitor.accept(readRow(rows));
        }
    }

    private static String originalFolderId(String name) {
        return UUID.nameUUIDFromBytes(("notes:folder:"+name).getBytes(StandardCharsets.UTF_8)).toString();
    }

    JSONObject folderIds() throws JSONException {
        JSONObject stored=new JSONObject(option("folderIds","{}"));
        JSONObject active=new JSONObject();
        for (String name:names("folders")) active.put(name,uuid(stored.optString(name,originalFolderId(name))));
        return active;
    }

    void namesSave(String key,Collection<String> names,Collection<Note> adjusted,String previous,String next) {
        SQLiteDatabase db=getWritableDatabase();
        db.beginTransaction();
        try {
            if ("folders".equals(key)) {
                JSONObject ids=folderIds();
                String id=previous==null ? Vault.newId() : ids.optString(previous,originalFolderId(previous));
                if (previous!=null) ids.remove(previous);
                if (next!=null) ids.put(next,id);
                optionSave("folderIds",ids.toString());
            }
            namesSave(key,names,adjusted);
            db.setTransactionSuccessful();
        } catch (JSONException error) { throw new IllegalStateException(error); }
        finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
    }

    JSONObject backupMetadata(boolean includeFolderIds) throws Exception {
        JSONObject wrap=portablePassword();
        JSONObject settings=new JSONObject();
        for (String key:PORTABLE_SETTINGS) {
            String value=option(key,"");
            if (!value.isEmpty()) settings.put(key,value);
        }
        JSONObject result=object("version",wrap==null ? 1 : 2,"folders",new JSONArray(names("folders")),
            "tags",new JSONArray(names("tags")),"settings",settings);
        if (wrap!=null) result.put("vault",wrap);
        if (includeFolderIds) result.put("folderIds",folderIds());
        return result;
    }

    static long transfer(InputStream in, OutputStream out, long limit) throws IOException {
        if (in == null) throw new IOException("Empty input");
        byte[] buffer = new byte[32768];
        long total = 0;
        for (int n; (n = in.read(buffer)) != -1;) {
            total += n;
            if (total > limit) throw new IOException("Size limit exceeded");
            out.write(buffer, 0, n);
        }
        return total;
    }
    Attachment add(InputStream stream, String name, String mime) throws IOException {
        String id = UUID.randomUUID().toString();
        File f = new File(files, id);
        try (InputStream in = stream; FileOutputStream out = new FileOutputStream(f)) {
            transfer(in, out, FILE_LIMIT);
            out.getFD().sync();
        } catch (IOException e) { f.delete(); throw e; }
        return new Attachment(id, name, mime);
    }
    synchronized void cleanFiles(Collection<Attachment> candidates) {
        if (candidates.isEmpty()) return;
        Set<String> unused=new HashSet<>();
        for (Attachment asset:candidates) unused.add(asset.id);
        visitNotes(note -> { for (Attachment asset:note.attachments) unused.remove(asset.id); });
        for (String id:unused) new File(files,id).delete();
    }
    synchronized void writeBackup(OutputStream target) throws IOException { writeBackup(target,NO_PROGRESS); }

    synchronized void writeBackup(OutputStream target,NotesArchive.Progress progress) throws IOException {
        SQLiteDatabase db=getReadableDatabase();
        db.beginTransactionNonExclusive();
        try (ZipOutputStream zip=new ZipOutputStream(target)) {
            Set<String> assets=new LinkedHashSet<>(), encrypted=new LinkedHashSet<>();
            long count=android.database.DatabaseUtils.queryNumEntries(db,"notes");
            long done=0;
            zip.putNextEntry(new ZipEntry("polya.json"));
            Writer manifest=new BufferedWriter(new OutputStreamWriter(zip,StandardCharsets.UTF_8));
            manifest.write("{\"notes\":[");
            try (Cursor rows=noteQuery(db,"SELECT payload,trashed_at FROM notes ORDER BY id",null)) {
                while (rows.moveToNext()) {
                    Note note=readRow(rows);
                    if (done>0) manifest.write(',');
                    manifest.write(note.json().toString());
                    for (Attachment asset:note.attachments) assets.add(asset.id);
                    encrypted.addAll(note.encryptedFiles);
                    progress.update(++done,-count);
                }
            }
            manifest.write("],\"version\":");
            // Include the password wrapper even if no notes are protected yet.
            JSONObject wrap=portablePassword();
            manifest.write(wrap==null ? "1" : "2");
            if (wrap!=null) {
                manifest.write(",\"vault\":");
                manifest.write(wrap.toString());
            }
            manifest.write(",\"folders\":");
            manifest.write(new JSONArray(names("folders")).toString());
            manifest.write(",\"tags\":");
            manifest.write(new JSONArray(names("tags")).toString());
            JSONObject settings=new JSONObject();
            for (String key : PORTABLE_SETTINGS) {
                String value=option(key,"");
                if (!value.isEmpty()) settings.put(key,value);
            }
            manifest.write(",\"folderIds\":");
            manifest.write(folderIds().toString());
            manifest.write(",\"settings\":");
            manifest.write(settings.toString());
            manifest.write('}');
            manifest.flush();
            zip.closeEntry();
            long total=count+assets.size()+encrypted.size();
            progress.update(done,total);
            for (String id:assets) {
                archiveFile(zip,"files/",files,id,FILE_LIMIT);
                progress.update(++done,total);
            }
            for (String id:encrypted) {
                archiveFile(zip,"sealed/",protectedFiles,id,Vault.ENCRYPTED_FILE_LIMIT);
                progress.update(++done,total);
            }
            zip.finish();
            db.setTransactionSuccessful();
        } catch (Exception error) {
            if (error instanceof java.util.concurrent.CancellationException) throw (java.util.concurrent.CancellationException)error;
            if (error instanceof IOException) throw (IOException)error;
            throw new IOException("Could not write backup",error);
        } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
    }

    synchronized void writeExport(OutputStream target) throws IOException { writeExport(target,NO_PROGRESS); }

    synchronized int writeExport(OutputStream target,NotesArchive.Progress progress) throws IOException {
        return writeExport(target,null,progress);
    }

    synchronized int writeExport(OutputStream target,byte[] key,NotesArchive.Progress progress) throws IOException {
        SQLiteDatabase db=getReadableDatabase();
        db.beginTransactionNonExclusive();
        try (ZipOutputStream zip=new ZipOutputStream(target);
             Cursor rows=noteQuery(db,"SELECT payload,trashed_at FROM notes ORDER BY id",null)) {
            NotesArchive.Markdown markdown=new NotesArchive.Markdown(zip);
            for (String name:names("folders")) markdown.folder(name);
            long total=android.database.DatabaseUtils.queryNumEntries(db,"notes");
            int omitted=0, done=0;
            while (rows.moveToNext()) {
                Note note=readRow(rows);
                if (note.locked() && note.state!=TRASH) {
                    if (key==null) omitted++;
                    else markdown.write(openNote(note,key),protectedFiles,key);
                } else markdown.write(note,files,null);
                progress.update(++done,total);
            }
            zip.finish();
            db.setTransactionSuccessful();
            return omitted;
        } catch (java.util.concurrent.CancellationException error) { throw error; }
        catch (Exception error) { throw new IOException(error); }
        finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
    }

    private static void archiveFile(ZipOutputStream zip,String prefix,File directory,String id,long limit) throws IOException {
        zip.putNextEntry(new ZipEntry(prefix+id));
        try (InputStream in=new FileInputStream(new File(directory,id))) { transfer(in,zip,limit); }
        zip.closeEntry();
    }

    private static final String[] PORTABLE_SETTINGS={"theme","gallery","sort","haptic","size","homeFoldersExpanded"};

    private void restoreSettings(JSONObject settings,boolean emptyLibrary) throws JSONException {
        if (!emptyLibrary || settings==null) return;
        for (String key:PORTABLE_SETTINGS) {
            String value=settings.optString(key);
            boolean valid;
            switch (key) {
                case "theme": valid=Arrays.asList("dark","light","system").contains(value); break;
                case "gallery": valid=Arrays.asList("true","false","preview").contains(value); break;
                case "sort": valid=Arrays.asList("modified","created","title").contains(value); break;
                case "size": valid=Arrays.asList("16","18","21","24").contains(value); break;
                default: valid=value.equals("true") || value.equals("false");
            }
            if (valid) optionSave(key,value);
        }
    }

    private String fingerprint(Note note) throws java.security.NoSuchAlgorithmException {
        byte[] bytes=note.json().toString().getBytes(StandardCharsets.UTF_8);
        return Vault.encode(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private boolean alreadyRestored(SQLiteDatabase db,String source) throws Exception {
        try (Cursor reference=db.rawQuery("SELECT local_id,applied FROM restore_receipts WHERE source=?",new String[]{source})) {
            if (!reference.moveToFirst()) return false;
            Note note=readNote(db,reference.getString(0));
            return note!=null && reference.getString(1).equals(fingerprint(note));
        }
    }

    private void rememberRestore(SQLiteDatabase db,String source,Note note) throws Exception {
        ContentValues values=new ContentValues();
        values.put("source",source);
        values.put("local_id",note.id);
        values.put("applied",fingerprint(note));
        if (db.insertWithOnConflict("restore_receipts",null,values,SQLiteDatabase.CONFLICT_REPLACE)<0)
            throw new IOException("Restore receipt could not be stored");
    }

    synchronized int mergeBackup(InputStream source) throws Exception {
        return mergeBackup(source,null,null);
    }

    synchronized int mergeBackup(InputStream source,char[] backupPassword,char[] currentPassword) throws Exception {
        return mergeBackup(source,backupPassword,currentPassword,NO_PROGRESS);
    }

    synchronized int mergeBackup(InputStream source,char[] backupPassword,char[] currentPassword,NotesArchive.Progress progress) throws Exception {
        return mergeBackup(source,backupPassword,currentPassword,false,progress);
    }

    synchronized int mergeBackup(InputStream source,char[] backupPassword,char[] currentPassword,
                                 boolean skipProtected,NotesArchive.Progress progress) throws Exception {
        return mergeBackup(source,backupPassword,currentPassword,skipProtected,progress,false,backupPassword);
    }

    synchronized int mergeBackup(InputStream source,char[] backupPassword,char[] currentPassword,boolean skipProtected,
                                 NotesArchive.Progress progress,boolean external,char[] protectedPassword) throws Exception {
        BufferedInputStream buffered=new BufferedInputStream(source);
        boolean encrypted=BackupCipher.encrypted(buffered);
        if (encrypted && backupPassword==null) throw new BackupCipher.PasswordRequired();
        byte[] stageKey=encrypted ? Vault.random(32) : null;
        File staging=new File(files.getParentFile(),"restore-"+UUID.randomUUID());
        if (!staging.mkdir()) { Vault.forget(stageKey); throw new IOException("Cannot stage restore"); }
        File journal=new File(staging,"promotions");
        List<Attachment> superseded=new ArrayList<>();
        List<String> supersededProtected=new ArrayList<>();
        byte[] incomingKey=null, localKey=null;
        boolean success=false;
        File manifestFile=new File(staging,"manifest");
        try {
            if (encrypted) {
                try (InputStream decrypted=BackupCipher.open(buffered,backupPassword,progress)) {
                    unpackEncrypted(decrypted,staging,manifestFile,stageKey,progress);
                }
            } else {
                File archive=new File(staging,"backup.zip");
                try (FileOutputStream out=new FileOutputStream(archive)) { transfer(buffered,out,BACKUP_LIMIT); }
                unpackBackup(archive,staging,manifestFile,progress);
                if (!archive.delete()) throw new IOException("Could not remove staged archive");
            }
            JSONObject header=readManifestHeader(manifestFile,staging,stageKey,progress);
            JSONArray incomingFolders=header.getJSONArray("folders"), incomingTags=header.getJSONArray("tags");
            int version=header.getInt("version");
            if (version!=1 && version!=2) throw new IOException("Unsupported backup");
            boolean containsProtected=header.getBoolean("containsProtected");
            if (containsProtected && version!=2) throw new IOException("Missing backup password wrapper");
            JSONObject incoming=containsProtected ? header.getJSONObject("vault") : null;
            JSONObject currentVault=incoming!=null && !skipProtected ? portablePassword() : null;
            boolean rekey=false;
            if (incoming!=null) {
                Vault.validate(incoming);
                if (!skipProtected) {
                    if (protectedPassword==null) throw new BackupPasswordRequired(false,false,encrypted);
                    try { incomingKey=Vault.passwordOpen(protectedPassword,incoming); }
                    catch (Vault.WrongPassword wrong) { throw new BackupPasswordRequired(false,true,encrypted); }
                    if (currentVault!=null && !incoming.getString("key").equals(currentVault.getString("key"))) {
                        try {
                            localKey=Vault.passwordOpen(currentPassword==null ? backupPassword : currentPassword,currentVault);
                        } catch (Vault.WrongPassword wrong) {
                            throw new BackupPasswordRequired(true,currentPassword!=null,encrypted);
                        }
                        rekey=!java.security.MessageDigest.isEqual(incomingKey,localKey);
                    }
                }
            }
            String adopt=incomingKey!=null && currentVault==null ? Vault.protectOnDevice(incoming) : null;
            Map<String,String> idMap=new HashMap<>();
            Set<String> imported=new HashSet<>();
            int restored=0;
            SQLiteDatabase db=getWritableDatabase();
            db.beginTransaction();
            try (ManifestInput manifestInput=new ManifestInput(stagedInput(manifestFile,stageKey,progress,MANIFEST_LIMIT));
                 android.util.JsonReader manifest=new android.util.JsonReader(manifestInput)) {
                boolean emptyLibrary=android.database.DatabaseUtils.queryNumEntries(db,"notes")==0;
                TreeSet<String> folders=names("folders"), tags=names("tags");
                JSONObject merged=folderIds();
                Map<String,String> folderMap=mergeFolders(folders,merged,incomingFolders,header.optJSONObject("folderIds"));
                manifest.beginObject();
                while (manifest.hasNext()) {
                    if ("notes".equals(manifest.nextName())) break;
                    manifest.skipValue();
                }
                manifest.beginArray();
                while (manifest.hasNext()) {
                    manifestInput.resetBudget();
                    Note n=Note.parse(readObject(manifest,0));
                    if (!imported.add(n.id)) throw new IOException("Duplicate note");
                    String sourceDigest=fingerprint(n);
                    n.folder=folderMap.getOrDefault(n.folder,n.folder);
                    progress.update(imported.size(),header.getLong("rowsCount"));
                    for (Attachment a : n.attachments) if (!idMap.containsKey(a.id) && !new File(staging, a.id).isFile()) throw new IOException("Incomplete backup");
                    if (n.locked()) {
                        if (incoming==null) throw new IOException("Missing backup password wrapper");
                        for (String id:n.encryptedFiles)
                            if (!new File(staging,"sealed-"+id).isFile()) throw new IOException("Incomplete encrypted backup");
                    }
                    if (n.locked() && skipProtected) continue;
                    if (alreadyRestored(db,sourceDigest)) continue;
                    Note current=readNote(db,n.id);
                    if (current!=null && current.locked() && !n.locked()) continue;
                    if (external && current!=null && sameExternal(current,n)) continue;
                    if (external && current==null) n.modified=n.created=System.currentTimeMillis();
                    if (current!=null && n.state==TRASH && n.trashedAt==0) n.trashedAt=current.trashedAt;
                    boolean duplicate=current!=null && current.json().toString().equals(n.json().toString()) && !rekey;
                    if (n.locked()) {
                        Note plain=openNote(n,incomingKey);
                        for (int a=0;a<n.encryptedFiles.size();a++) {
                            String id=n.encryptedFiles.get(a);
                            File staged=new File(staging,"sealed-"+id);
                            if (!staged.isFile()) throw new IOException("Incomplete encrypted backup");
                            if (rekey) {
                                Attachment old=plain.attachments.get(a);
                                String fresh=Vault.newId();
                                File target=new File(protectedFiles,fresh);
                                recordPromotion(journal,target,true);
                                Vault.resealFile(staged,id,incomingKey,target,fresh,localKey);
                                plain.attachments.set(a,new Attachment(fresh,old.name,old.mime));
                            } else {
                                File target=new File(protectedFiles,id);
                                Vault.forget(Vault.openFile(staged,incomingKey,id));
                                if (target.exists()) {
                                    if (!sameFile(staged,target)) throw new IOException("Conflicting encrypted attachment");
                                } else {
                                    recordPromotion(journal,target,true);
                                    try (InputStream in=new FileInputStream(staged); FileOutputStream out=new FileOutputStream(target)) {
                                        transfer(in,out,Vault.ENCRYPTED_FILE_LIMIT);
                                        out.getFD().sync();
                                    }
                                }
                            }
                        }
                        if (rekey) n=sealNote(plain,localKey);
                        if (!duplicate) {
                            preservePrior(db,current,n,superseded,supersededProtected,progress);
                            writeNote(db,n);
                            rememberRestore(db,sourceDigest,n);
                            progress.restored(n);
                            restored++;
                        }
                        continue;
                    }
                    for (int a = 0; a < n.attachments.size(); a++) {
                        Attachment attachment = n.attachments.get(a);
                        String id = idMap.get(attachment.id);
                        if (id == null) {
                            File sourceFile=new File(staging,attachment.id);
                            id=attachment.id;
                            File target=new File(files,id);
                            boolean same=target.isFile() && (stageKey==null ? sameFile(sourceFile,target)
                                : sameFile(stagedInput(sourceFile,stageKey,progress,FILE_LIMIT),target));
                            if (!same) {
                                if (target.exists()) { id=Vault.newId(); target=new File(files,id); }
                                recordPromotion(journal,target,false);
                                if (stageKey==null) {
                                    if (!sourceFile.renameTo(target)) throw new IOException("Attachment restore failed");
                                } else {
                                    try (InputStream input=stagedInput(sourceFile,stageKey,progress,FILE_LIMIT);
                                         FileOutputStream out=new FileOutputStream(target)) {
                                        transfer(input,out,FILE_LIMIT);
                                        out.getFD().sync();
                                    }
                                }
                            }
                            idMap.put(attachment.id,id);
                        }
                        n.attachments.set(a, new Attachment(id, attachment.name, attachment.mime));
                    }
                    if (current!=null) {
                        if (current.json().toString().equals(n.json().toString())) continue;
                        if (external || current.locked()) n.id=Vault.newId();
                        else preservePrior(db,current,n,superseded,supersededProtected,progress);
                    }
                    writeNote(db,n);
                    rememberRestore(db,sourceDigest,n);
                    progress.restored(n);
                    restored++;
                }
                manifest.endArray();
                for (int i=0;i<incomingTags.length();i++) tags.add(incomingTags.getString(i));
                if (adopt!=null) optionSave(VAULT,adopt);
                optionSave("folderIds",merged.toString());
                optionSave("folders",new JSONArray(folders).toString());
                optionSave("tags",new JSONArray(tags).toString());
                restoreSettings(header.optJSONObject("settings"),emptyLibrary);
                progress.update(imported.size(),header.getLong("rowsCount"));
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); if (!db.inTransaction()) NoteWidgets.refresh(application); }
            success=true;
            try { cleanFiles(superseded); cleanEncrypted(supersededProtected); }
            catch (RuntimeException ignored) { android.util.Log.w("Graphite","Restore cleanup incomplete"); }
            return restored;
        } finally {
            Vault.forget(incomingKey);
            Vault.forget(stageKey);
            Vault.forget(localKey);
            if (success || !journal.isFile()) deleteStage(staging,true);
            else {
                try { recoverIncompleteRestores(); }
                catch (RuntimeException ignored) { deleteStage(staging,false); }
            }
        }
    }

    private static void recordPromotion(File journal,File target,boolean encrypted) throws IOException {
        try (FileOutputStream append=new FileOutputStream(journal,true)) {
            append.write(((encrypted ? "s" : "p")+target.getName()+"\n").getBytes(StandardCharsets.US_ASCII));
            append.getFD().sync();
        }
    }

    private static void deleteStage(File staging,boolean removeJournal) {
        File[] children=staging.listFiles();
        if (children!=null) for (File child:children)
            if (removeJournal || !child.getName().equals("promotions")) child.delete();
        staging.delete();
    }

    synchronized void recoverIncompleteRestores() {
        File[] abandoned=files.getParentFile().listFiles((folder,name) -> name.matches("restore-[a-f0-9-]{36}"));
        if (abandoned==null || abandoned.length==0) return;
        Set<String> live=new HashSet<>();
        visitNotes(note -> {
            for (Attachment attachment:note.attachments) live.add("p"+attachment.id);
            for (String sealed:note.encryptedFiles) live.add("s"+sealed);
        });
        for (File directory:abandoned) {
            File journal=new File(directory,"promotions");
            boolean cleaned=true;
            if (journal.isFile()) {
                try (BufferedReader input=new BufferedReader(new FileReader(journal))) {
                    for (String row;(row=input.readLine())!=null;) {
                        if (row.length()!=37 || row.charAt(0)!='p' && row.charAt(0)!='s') continue;
                        if (live.contains(row)) continue;
                        File orphan=new File(row.charAt(0)=='p' ? files : protectedFiles,uuid(row.substring(1)));
                        if (orphan.exists() && !orphan.delete()) cleaned=false;
                    }
                } catch (Exception failure) { cleaned=false; }
            }
            deleteStage(directory,cleaned);
        }
    }

    private static boolean sameExternal(Note left,Note right) {
        if (!left.title.equals(right.title) || !left.body.equals(right.body) || !left.folder.equals(right.folder)
            || !left.styles.toString().equals(right.styles.toString()) || left.attachments.size()!=right.attachments.size())
            return false;
        for (int i=0;i<left.attachments.size();i++)
            if (!left.attachments.get(i).json().toString().equals(right.attachments.get(i).json().toString())) return false;
        return true;
    }

    private static Map<String,String> mergeFolders(Set<String> names,JSONObject local,JSONArray incoming,JSONObject incomingIds)
        throws JSONException {
        Map<String,String> byId=new HashMap<>(), mapping=new HashMap<>();
        for (Iterator<String> iterator=local.keys();iterator.hasNext();) {
            String name=iterator.next();
            byId.put(local.getString(name),name);
        }
        for (int i=0;i<incoming.length();i++) {
            String raw=incoming.getString(i);
            String id=incomingIds!=null && incomingIds.has(raw) ? uuid(incomingIds.getString(raw)) : originalFolderId(raw);
            String name=byId.get(id);
            if (name==null) {
                name=raw;
                if (incomingIds!=null) {
                    for (int suffix=2;local.has(name);suffix++) name=raw+" ("+suffix+")";
                }
                if (!local.has(name)) local.put(name,id);
                byId.put(id,name);
            }
            names.add(name);
            mapping.put(raw,name);
        }
        return mapping;
    }

    private void preservePrior(SQLiteDatabase db,Note current,Note incoming,List<Attachment> ordinary,List<String> encrypted,
                               NotesArchive.Progress progress) throws Exception {
        if (current==null) return;
        // Keep a single archived recovery version. Never turn a protected row into a plaintext revision.
        if (current.locked()!=incoming.locked()) {
            incoming.id=Vault.newId();
            return;
        }
        String history=UUID.nameUUIDFromBytes(("graphite-restore-history:"+current.id).getBytes(StandardCharsets.UTF_8)).toString();
        Note prior=readNote(db,history);
        if (prior!=null) {
            ordinary.addAll(prior.attachments);
            encrypted.addAll(prior.encryptedFiles);
        }
        current.id=history;
        current.state=ARCHIVE;
        current.previous=ARCHIVE;
        current.reminder="";
        current.repeat=0;
        writeNote(db,current);
        progress.restored(current);
    }

    private static final OutputStream DISCARD=new OutputStream() {
        @Override public void write(int value) {}
        @Override public void write(byte[] data,int offset,int length) {}
    };

    private static void unpackBackup(File archive,File staging,File manifest,NotesArchive.Progress progress) throws Exception {
        long remaining=BACKUP_LIMIT;
        try (ZipFile zip=new ZipFile(archive)) {
            if (zip.size()>ENTRY_LIMIT) throw new IOException("Too many backup entries");
            int done=0;
            boolean hasManifest=false;
            Enumeration<? extends ZipEntry> entries=zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry=entries.nextElement();
                String name=entry.getName();
                File path;
                long limit;
                if (name.equals("polya.json") && !hasManifest) {
                    path=manifest; limit=MANIFEST_LIMIT; hasManifest=true;
                } else if (name.startsWith("files/")) {
                    path=new File(staging,uuid(name.substring(6))); limit=FILE_LIMIT;
                } else if (name.startsWith("sealed/")) {
                    path=new File(staging,"sealed-"+uuid(name.substring(7))); limit=Vault.ENCRYPTED_FILE_LIMIT;
                } else if (name.startsWith("notes/") && name.endsWith(".md")) {
                    path=null; limit=MANIFEST_LIMIT;
                } else throw new IOException("Unknown or duplicate backup entry");
                if (path!=null && !path.createNewFile()) throw new IOException("Duplicate entry");
                CRC32 crc=new CRC32();
                try (CheckedInputStream in=new CheckedInputStream(zip.getInputStream(entry),crc) {
                    @Override public int read(byte[] data,int offset,int length) throws IOException {
                        progress.check();
                        return super.read(data,offset,length);
                    }
                }; OutputStream out=path==null ? DISCARD : new FileOutputStream(path)) {
                    long length=transfer(in,out,Math.min(limit,remaining));
                    if (length!=entry.getSize() || crc.getValue()!=entry.getCrc()) throw new IOException("Damaged backup entry");
                    remaining-=length;
                    if (out instanceof FileOutputStream) ((FileOutputStream)out).getFD().sync();
                }
                progress.update(++done,zip.size());
            }
            if (!hasManifest) throw new IOException("Missing backup manifest");
        }
    }

    private static InputStream stagedInput(File file,byte[] key,NotesArchive.Progress progress,long limit) throws IOException {
        return key==null ? new FileInputStream(file) : BackupCipher.staged(file,key,progress,limit);
    }

    private static boolean sameFile(InputStream source,File target) throws IOException {
        try (InputStream left=new BufferedInputStream(source); InputStream right=new BufferedInputStream(new FileInputStream(target))) {
            byte[] a=new byte[8192], b=new byte[8192];
            try {
                for (;;) {
                    int size=left.read(a);
                    if (size<0) return right.read()==-1;
                    int offset=0;
                    while (offset<size) {
                        int read=right.read(b,offset,size-offset);
                        if (read<0) return false;
                        offset+=read;
                    }
                    for (int i=0;i<size;i++) if (a[i]!=b[i]) return false;
                }
            } finally { Vault.forget(a); Vault.forget(b); }
        }
    }

    private static void unpackEncrypted(InputStream decrypted,File staging,File manifest,byte[] key,
                                        NotesArchive.Progress progress) throws Exception {
        ZipInputStream zip=new ZipInputStream(decrypted);
        long remaining=BACKUP_LIMIT;
        int done=0;
        try {
            for (ZipEntry entry; (entry=zip.getNextEntry())!=null;) {
                progress.check();
                if (++done>ENTRY_LIMIT) throw new IOException("Too many backup entries");
                String name=entry.getName();
                File path;
                long limit;
                boolean protectStage=true;
                if (name.equals("polya.json")) { path=manifest; limit=MANIFEST_LIMIT; }
                else if (name.startsWith("files/")) { path=new File(staging,uuid(name.substring(6))); limit=FILE_LIMIT; }
                else if (name.startsWith("sealed/")) {
                    path=new File(staging,"sealed-"+uuid(name.substring(7)));
                    limit=Vault.ENCRYPTED_FILE_LIMIT;
                    protectStage=false;
                } else throw new IOException("Unknown backup entry");
                if (!path.createNewFile()) throw new IOException("Duplicate backup entry");
                try (OutputStream output=protectStage ? BackupCipher.stage(path,key,progress,limit) : new FileOutputStream(path)) {
                    remaining-=transfer(zip,output,Math.min(remaining,limit));
                }
                zip.closeEntry();
                progress.update(done,-1);
            }
            // ZipInputStream stops at the central directory. Read through the authenticated final record.
            transfer(decrypted,DISCARD,BACKUP_LIMIT);
            if (!manifest.isFile()) throw new IOException("Missing backup manifest");
        } finally { zip.close(); }
    }

    private static final class ManifestInput extends FilterReader {
        private static final int VALUE_LIMIT=8*1024*1024;
        private int remaining=VALUE_LIMIT;

        ManifestInput(InputStream source) {
            super(new BufferedReader(new InputStreamReader(source,StandardCharsets.UTF_8)));
        }

        void resetBudget() { remaining=VALUE_LIMIT; }

        @Override public int read(char[] buffer,int start,int count) throws IOException {
            if (remaining<=0) throw new IOException("Backup record is too large");
            int read=in.read(buffer,start,Math.min(count,remaining));
            if (read>0) remaining-=read;
            return read;
        }
    }

    private static JSONObject readManifestHeader(File file,File staging,byte[] stageKey,NotesArchive.Progress progress) throws Exception {
        JSONObject header=new JSONObject();
        Set<String> fields=new HashSet<>();
        try (ManifestInput input=new ManifestInput(stagedInput(file,stageKey,progress,MANIFEST_LIMIT));
             android.util.JsonReader reader=new android.util.JsonReader(input)) {
            reader.beginObject();
            while (reader.hasNext()) {
                input.resetBudget();
                String name=reader.nextName();
                if (!fields.add(name)) throw new IOException("Duplicate manifest key");
                if (name.equals("notes")) {
                    reader.beginArray();
                    long count=0;
                    boolean containsProtected=false;
                    Set<String> ids=new HashSet<>();
                    while (reader.hasNext()) {
                        input.resetBudget();
                        progress.check();
                        Note note=Note.parse(readObject(reader,0));
                        if (!ids.add(note.id)) throw new IOException("Duplicate note");
                        for (Attachment attachment:note.attachments)
                            if (!new File(staging,attachment.id).isFile()) throw new IOException("Incomplete backup");
                        for (String id:note.encryptedFiles)
                            if (!new File(staging,"sealed-"+id).isFile()) throw new IOException("Incomplete encrypted backup");
                        containsProtected|=note.locked();
                        count++;
                    }
                    reader.endArray();
                    header.put("rowsCount",count);
                    header.put("containsProtected",containsProtected);
                } else if (Arrays.asList("version","vault","folders","tags","settings","folderIds").contains(name)) {
                    header.put(name,readValue(reader,0));
                } else reader.skipValue();
            }
            reader.endObject();
            if (!fields.contains("notes") || reader.peek()!=android.util.JsonToken.END_DOCUMENT)
                throw new IOException("Incomplete manifest");
        }
        return header;
    }

    private static JSONObject readObject(android.util.JsonReader reader,int depth) throws Exception {
        JSONObject object=new JSONObject();
        reader.beginObject();
        while (reader.hasNext()) {
            String name=reader.nextName();
            if (object.has(name)) throw new IOException("Duplicate JSON key");
            object.put(name,readValue(reader,depth+1));
        }
        reader.endObject();
        return object;
    }

    private static Object readValue(android.util.JsonReader reader,int depth) throws Exception {
        if (depth>48) throw new IOException("JSON too deeply nested");
        switch (reader.peek()) {
            case BEGIN_OBJECT: return readObject(reader,depth);
            case BEGIN_ARRAY:
                JSONArray list=new JSONArray();
                reader.beginArray();
                while (reader.hasNext()) list.put(readValue(reader,depth+1));
                reader.endArray();
                return list;
            case BOOLEAN: return reader.nextBoolean();
            case NUMBER:
                String number=reader.nextString();
                try { return Long.parseLong(number); }
                catch (NumberFormatException error) { return Double.parseDouble(number); }
            case STRING: return reader.nextString();
            case NULL: reader.nextNull(); return JSONObject.NULL;
            default: throw new IOException("Invalid JSON");
        }
    }

    private boolean sameFile(File a,File b) throws IOException {
        if (a.length()!=b.length()) return false;
        try (InputStream first=new FileInputStream(a); InputStream second=new FileInputStream(b)) {
            byte[] left=new byte[32768], right=new byte[32768];
            for (int n;(n=first.read(left))!=-1;) {
                int read=0;
                while (read<n) {
                    int amount=second.read(right,read,n-read);
                    if (amount<0) return false;
                    read+=amount;
                }
                for (int i=0;i<n;i++) if (left[i]!=right[i]) return false;
            }
            return second.read()==-1;
        }
    }

    static final class BackupPasswordRequired extends IOException {
        final boolean current, incorrect, encrypted;
        BackupPasswordRequired(boolean current,boolean incorrect,boolean encrypted) {
            this.current=current;
            this.incorrect=incorrect;
            this.encrypted=encrypted;
        }
    }
}
