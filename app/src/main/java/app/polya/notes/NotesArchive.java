package app.polya.notes;

import static app.polya.notes.AppLanguage.t;

import android.net.Uri;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class NotesArchive {
    interface Progress {
        void update(long done,long total);
        default void check() {}
        default void restored(NotesStore.Note note) {}
    }

    static final String MARKDOWN_HEADER="<!-- Graphite Flow export -->\n";
    private NotesArchive() {}

    static String filename(String input,int max) {
        String name=Normalizer.normalize(input,Normalizer.Form.NFC)
            .replaceAll("[\\p{Cntrl}<>:\"/\\\\|?*]","_").trim()
            .replaceAll("[. ]+$","");
        if (name.isEmpty()) name=t(R.string.ui_untitled);
        if (name.matches("(?iu)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")) name="_"+name;
        int count=Math.min(max,name.codePointCount(0,name.length()));
        return name.substring(0,name.offsetByCodePoints(0,count)).replaceAll("[. ]+$","");
    }

    static final class Markdown {
        private final ZipOutputStream zip;
        private final Map<String,String> directories=new HashMap<>();
        private final Map<String,Set<String>> names=new HashMap<>();
        private final Map<String,Map<String,Integer>> nextSuffix=new HashMap<>();

        Markdown(ZipOutputStream zip) {
            this.zip=zip;
            directories.put("","");
            reserve("","_Вложения");
        }

        void folder(String folder) throws IOException {
            if (!folder.isEmpty()) directory(folder);
        }

        private String directory(String name) throws IOException {
            String existing=directories.get(name);
            if (existing!=null) return existing;
            int separator=name.chars().filter(character -> character=='/').limit(17).count()<=16 ? name.lastIndexOf('/') : -1;
            String parent=separator>0 ? directory(name.substring(0,separator)) : "";
            String leaf=separator>=0 ? name.substring(separator+1) : name;
            String component=reserve(parent,filename(leaf,56));
            String candidate=parent.isEmpty() ? component : parent+"/"+component;
            zip.putNextEntry(new ZipEntry(candidate+"/"));
            zip.closeEntry();
            directories.put(name,candidate);
            return candidate;
        }

        private String reserve(String directory,String name) {
            Set<String> used=names.computeIfAbsent(directory, ignored -> new HashSet<>());
            String base=name.toLowerCase(Locale.ROOT);
            if (used.add(base)) return name;
            Map<String,Integer> suffix=nextSuffix.computeIfAbsent(directory,ignored -> new HashMap<>());
            int index=suffix.getOrDefault(base,2), dot=name.lastIndexOf('.');
            String candidate;
            do {
                candidate=dot>0 ? name.substring(0,dot)+" ("+index+")"+name.substring(dot)
                    : name+" ("+index+")";
                index++;
            } while (!used.add(candidate.toLowerCase(Locale.ROOT)));
            suffix.put(base,index);
            return candidate;
        }

        void write(NotesStore.Note note,File assets,byte[] key) throws IOException {
            if (note.locked() || note.state==NotesStore.TRASH) return;
            String directory=directory(note.folder);
            String prefix=directory.isEmpty() ? "" : directory+"/";
            String entry=reserve(directory,filename(note.label(),72)+".md");
            Map<String,String> paths=new HashMap<>();
            if (!note.attachments.isEmpty()) {
                String assetDir="_Вложения/"+note.id;
                for (NotesStore.Attachment asset:note.attachments) {
                    if (paths.containsKey(asset.id)) continue;
                    String filename=reserve(assetDir,filename(asset.name,72));
                    String target=assetDir+"/"+filename;
                    zip.putNextEntry(new ZipEntry(target));
                    File source=new File(assets,asset.id);
                    if (key==null) {
                        try (InputStream in=new FileInputStream(source)) { NotesStore.transfer(in,zip,NotesStore.FILE_LIMIT); }
                    } else {
                        byte[] content=null;
                        try { content=Vault.openFile(source,key,asset.id); zip.write(content); }
                        catch (Exception error) { throw new IOException("Could not export attachment",error); }
                        finally { Vault.forget(content); }
                    }
                    zip.closeEntry();
                    String upward=directory.isEmpty() ? "" : String.join("",Collections.nCopies(
                        (int)directory.chars().filter(ch -> ch=='/').count()+1,"../"));
                    paths.put(asset.id,upward+Uri.encode(target,"/").replace("(","%28").replace(")","%29"));
                }
            }
            zip.putNextEntry(new ZipEntry(prefix+entry));
            zip.write(MARKDOWN_HEADER.getBytes(StandardCharsets.UTF_8));
            zip.write(RichText.markdown(note,a -> paths.get(a.id)).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }
}
