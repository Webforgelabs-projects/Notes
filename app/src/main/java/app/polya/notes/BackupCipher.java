package app.polya.notes;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.Arrays;
import javax.crypto.*;
import javax.crypto.spec.*;

final class BackupCipher {
    static final String OPTION="encryptedBackupProfile";
    private static final String ALIAS="graphite.backup.profile.v1";
    private static final byte[] MAGIC={71,82,65,80,72,73,84,69};
    private static final int VERSION=1, ROUNDS=600_000, CHUNK=128*1024, SALT=16, TAG=16;
    private static final long LIMIT=NotesStore.BACKUP_LIMIT+4L*1024*1024;
    private static final byte[] DOMAIN="Graphite Flow backup AES-256-GCM v1".getBytes(StandardCharsets.US_ASCII);

    static final class PasswordRequired extends IOException {}
    static final class Invalid extends IOException {
        Invalid(Throwable cause) { super("Invalid encrypted backup",cause); }
        Invalid() { this(null); }
    }

    private BackupCipher() {}

    static String configure(char[] password) throws Exception {
        byte[] salt=Vault.random(SALT);
        byte[] root=derive(password,salt);
        try {
            Cipher wrap=Cipher.getInstance("AES/GCM/NoPadding");
            wrap.init(Cipher.ENCRYPT_MODE,deviceKey(true));
            wrap.updateAAD(salt);
            return Vault.encode(ByteBuffer.allocate(76).put(salt).put(wrap.getIV()).put(wrap.doFinal(root)).array());
        } finally { Vault.forget(root); }
    }

    private static synchronized java.security.Key deviceKey(boolean create) throws Exception {
        KeyStore keys=KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        if (keys.containsAlias(ALIAS)) return keys.getKey(ALIAS,null);
        if (!create) throw new KeyStoreException("Backup key unavailable");
        KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return generator.generateKey();
    }

    private static byte[] derive(char[] password,byte[] salt) throws GeneralSecurityException {
        PBEKeySpec spec=new PBEKeySpec(password,salt,ROUNDS,256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        finally { spec.clearPassword(); }
    }

    private static byte[] archiveKey(byte[] root,byte[] salt) throws GeneralSecurityException {
        Mac mac=Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt,"HmacSHA256"));
        byte[] extracted=mac.doFinal(root);
        try {
            mac.init(new SecretKeySpec(extracted,"HmacSHA256"));
            mac.update(DOMAIN);
            return mac.doFinal(new byte[]{1});
        } finally { Vault.forget(extracted); }
    }

    static boolean encrypted(BufferedInputStream input) throws IOException {
        input.mark(MAGIC.length);
        byte[] test=new byte[MAGIC.length];
        int read=0;
        while (read<test.length) {
            int count=input.read(test,read,test.length-read);
            if (count<0) break;
            read+=count;
        }
        input.reset();
        return read==test.length && Arrays.equals(test,MAGIC);
    }

    private static byte[] record(byte[] key,byte[] header,int counter,byte[] data,int length,boolean write) throws Exception {
        byte[] nonce=ByteBuffer.allocate(12).put(header,header.length-8,8).putInt(counter).array();
        Cipher gcm=Cipher.getInstance("AES/GCM/NoPadding");
        gcm.init(write ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,nonce));
        gcm.updateAAD(header);
        gcm.updateAAD(ByteBuffer.allocate(8).putInt(counter).putInt(write ? length : length-TAG).array());
        return gcm.doFinal(data,0,length);
    }

    static void write(NotesStore store,OutputStream output,String profile,NotesArchive.Progress progress) throws Exception {
        if (profile.isEmpty()) { store.writeBackup(output,progress); return; }
        byte[] local=Vault.decode(profile);
        if (local.length!=76) throw new Invalid();
        byte[] salt=Arrays.copyOf(local,SALT);
        Cipher wrap=Cipher.getInstance("AES/GCM/NoPadding");
        wrap.init(Cipher.DECRYPT_MODE,deviceKey(false),new GCMParameterSpec(128,local,SALT,12));
        wrap.updateAAD(salt);
        byte[] root=wrap.doFinal(local,SALT+12,48);
        byte[] random=Vault.random(SALT);
        byte[] key=null;
        try {
            key=archiveKey(root,random);
            byte[] header=ByteBuffer.allocate(53).put(MAGIC).put((byte)VERSION).putInt(ROUNDS)
                .put(salt).put(random).put(Vault.random(8)).array();
            try (OutputStream records=writer(output,key,header,progress,NotesStore.BACKUP_LIMIT)) {
                store.writeBackup(new FilterOutputStream(records) {
                    @Override public void write(byte[] data,int offset,int length) throws IOException {
                        out.write(data,offset,length);
                    }
                    @Override public void close() {}
                },progress);
            }
        } finally { Vault.forget(root); Vault.forget(key); }
    }

    static InputStream open(InputStream source,char[] password,NotesArchive.Progress progress) throws Exception {
        if (password==null) throw new PasswordRequired();
        DataInputStream input=new DataInputStream(source);
        byte[] header=new byte[53];
        input.readFully(header);
        ByteBuffer parameters=ByteBuffer.wrap(header);
        byte[] magic=new byte[MAGIC.length];
        parameters.get(magic);
        if (!Arrays.equals(magic,MAGIC) || parameters.get()!=VERSION || parameters.getInt()!=ROUNDS) throw new Invalid();
        byte[] salt=new byte[SALT], random=new byte[SALT];
        parameters.get(salt).get(random);
        byte[] root=derive(password,salt);
        final byte[] key;
        try { key=archiveKey(root,random); }
        finally { Vault.forget(root); }
        return reader(input,key,header,progress,LIMIT);
    }

    static OutputStream stage(File file,byte[] key,NotesArchive.Progress progress,long limit) throws IOException {
        byte[] header=Vault.random(24);
        byte[] specific=stageKey(key,header);
        try {
            OutputStream staged=writer(new FileOutputStream(file),specific,header,progress,limit);
            return new FilterOutputStream(staged) {
                @Override public void write(byte[] data,int offset,int length) throws IOException {
                    out.write(data,offset,length);
                }
                @Override public void close() throws IOException {
                    try { out.close(); }
                    finally { Vault.forget(specific); }
                }
            };
        } catch (IOException error) { Vault.forget(specific); file.delete(); throw error; }
    }

    static InputStream staged(File file,byte[] key,NotesArchive.Progress progress,long limit) throws IOException {
        DataInputStream input=new DataInputStream(new FileInputStream(file));
        try {
            byte[] header=new byte[24];
            input.readFully(header);
            return reader(input,stageKey(key,header),header,progress,limit+4L*1024*1024);
        } catch (IOException error) { input.close(); throw error; }
    }

    private static byte[] stageKey(byte[] root,byte[] header) throws IOException {
        try { return archiveKey(root,header); }
        catch (GeneralSecurityException error) { throw new Invalid(error); }
    }

    private static OutputStream writer(OutputStream output,byte[] key,byte[] header,NotesArchive.Progress progress,long limit)
        throws IOException {
        DataOutputStream target=new DataOutputStream(output);
        try { target.write(header); }
        catch (IOException error) { target.close(); throw error; }
        return new OutputStream() {
            final byte[] buffer=new byte[CHUNK];
            int count,counter;
            long total;
            boolean closed;
            @Override public void write(int value) throws IOException {
                buffer[count++]=(byte)value;
                if (count==CHUNK) emit();
            }
            @Override public void write(byte[] data,int offset,int length) throws IOException {
                while (length>0) {
                    int take=Math.min(length,CHUNK-count);
                    System.arraycopy(data,offset,buffer,count,take);
                    count+=take; offset+=take; length-=take;
                    if (count==CHUNK) emit();
                }
            }
            private void emit() throws IOException {
                progress.check();
                if ((total+=count)>limit) throw new Invalid();
                try {
                    target.writeInt(count);
                    target.write(record(key,header,counter++,buffer,count,true));
                    count=0;
                } catch (IOException error) { throw error; }
                catch (Exception error) { throw new Invalid(error); }
            }
            @Override public void close() throws IOException {
                if (closed) return;
                closed=true;
                try {
                    if (count>0) emit();
                    emit();
                    target.flush();
                } finally {
                    Vault.forget(buffer);
                    target.close();
                }
            }
        };
    }

    private static InputStream reader(DataInputStream input,byte[] key,byte[] header,NotesArchive.Progress progress,long limit) {
        return new InputStream() {
            final byte[] ciphertext=new byte[CHUNK+TAG];
            byte[] plaintext;
            int counter,position;
            long total;
            boolean end;
            private boolean next() throws IOException {
                if (end) return false;
                if (plaintext!=null && position<plaintext.length) return true;
                Vault.forget(plaintext);
                plaintext=null;
                progress.check();
                try {
                    int length=input.readInt();
                    if (length<0 || length>CHUNK || (total+=length+4+TAG)>limit) throw new Invalid();
                    input.readFully(ciphertext,0,length+TAG);
                    plaintext=record(key,header,counter++,ciphertext,length+TAG,false);
                    position=0;
                    if (length!=0) return true;
                    if (input.read()!=-1) throw new Invalid();
                    end=true;
                    return false;
                } catch (Invalid error) { throw error; }
                catch (Exception error) { throw new Invalid(error); }
            }
            @Override public int read() throws IOException { return next() ? plaintext[position++]&255 : -1; }
            @Override public int read(byte[] data,int offset,int length) throws IOException {
                if (length==0) return 0;
                if (!next()) return -1;
                int take=Math.min(length,plaintext.length-position);
                System.arraycopy(plaintext,position,data,offset,take);
                position+=take;
                return take;
            }
            @Override public void close() throws IOException {
                Vault.forget(key);
                Vault.forget(plaintext);
                input.close();
            }
        };
    }
}
