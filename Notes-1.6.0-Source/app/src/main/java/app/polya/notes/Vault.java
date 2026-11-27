package app.polya.notes;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import org.json.JSONException;
import org.json.JSONObject;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;

final class Vault {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITERATIONS = 600_000, IV_SIZE = 12;
    private static final String DEVICE_ALIAS = "notes.vault.device.v1";
    static final long ENCRYPTED_FILE_LIMIT = NotesStore.FILE_LIMIT + IV_SIZE + 16;

    static byte[] random(int size) {
        byte[] bytes = new byte[size];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    static void forget(byte[] bytes) { if (bytes != null) Arrays.fill(bytes,(byte)0); }
    static void forget(char[] chars) { if (chars != null) Arrays.fill(chars,'\0'); }
    static String encode(byte[] bytes) { return Base64.encodeToString(bytes,Base64.NO_WRAP); }
    static byte[] decode(String encoded) { return Base64.decode(encoded,Base64.NO_WRAP); }

    static JSONObject passwordWrap(char[] password, byte[] master, String id) throws GeneralSecurityException {
        byte[] salt = random(24);
        byte[] derived = derive(password,salt,ITERATIONS);
        try {
            return NotesStore.object("v",1,"id",id,"salt",encode(salt),"rounds",ITERATIONS,
                "key",encode(seal(master,derived,"password:"+id)));
        } finally { forget(derived); }
    }

    static String validate(JSONObject wrap) throws JSONException {
        if (wrap.getInt("v") != 1 || wrap.getInt("rounds") != ITERATIONS ||
            decode(wrap.getString("salt")).length != 24 || decode(wrap.getString("key")).length != 60)
            throw new JSONException("Invalid password wrapper");
        return NotesStore.uuid(wrap.getString("id"));
    }

    static byte[] passwordOpen(char[] password,JSONObject wrap) throws GeneralSecurityException, JSONException {
        String id=validate(wrap);
        byte[] derived=derive(password,decode(wrap.getString("salt")),wrap.getInt("rounds"));
        try {
            return open(decode(wrap.getString("key")),derived,"password:"+id);
        } catch (AEADBadTagException error) {
            throw new WrongPassword();
        } finally { forget(derived); }
    }

    private static byte[] derive(char[] password,byte[] salt,int rounds) throws GeneralSecurityException {
        PBEKeySpec spec=new PBEKeySpec(password,salt,rounds,256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        finally { spec.clearPassword(); }
    }

    private static synchronized SecretKey deviceKey(boolean create) throws Exception {
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        KeyStore.Entry entry=store.getEntry(DEVICE_ALIAS,null);
        if (entry instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry)entry).getSecretKey();
        if (!create) throw new GeneralSecurityException("Missing device vault key");
        KeyGenerator keys=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        keys.init(new KeyGenParameterSpec.Builder(DEVICE_ALIAS,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return keys.generateKey();
    }

    static String protectOnDevice(JSONObject wrap) throws Exception {
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,deviceKey(true));
        cipher.updateAAD("notes-vault-device-v1".getBytes(StandardCharsets.UTF_8));
        byte[] plaintext=wrap.toString().getBytes(StandardCharsets.UTF_8);
        try { return encode(join(cipher.getIV(),cipher.doFinal(plaintext))); }
        finally { forget(plaintext); }
    }

    static JSONObject deviceOpen(String local) throws Exception {
        byte[] value=decode(local);
        Cipher cipher=cipher(Cipher.DECRYPT_MODE,deviceKey(false),Arrays.copyOf(value,IV_SIZE),"notes-vault-device-v1");
        byte[] plaintext=cipher.doFinal(value,IV_SIZE,value.length-IV_SIZE);
        try { return new JSONObject(new String(plaintext,StandardCharsets.UTF_8)); }
        finally { forget(plaintext); }
    }

    static byte[] seal(byte[] plaintext,byte[] key,String purpose) throws GeneralSecurityException {
        byte[] iv=random(IV_SIZE);
        return join(iv,cipher(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"AES"),iv,purpose).doFinal(plaintext));
    }

    static byte[] open(byte[] value,byte[] key,String purpose) throws GeneralSecurityException {
        if (value.length<IV_SIZE+16) throw new GeneralSecurityException("Incomplete encrypted data");
        return cipher(Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),Arrays.copyOf(value,IV_SIZE),purpose)
            .doFinal(value,IV_SIZE,value.length-IV_SIZE);
    }

    private static Cipher cipher(int mode,SecretKey key,byte[] iv,String purpose) throws GeneralSecurityException {
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode,key,new GCMParameterSpec(128,iv));
        cipher.updateAAD(purpose.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private static byte[] join(byte[] first,byte[] second) {
        byte[] bytes=Arrays.copyOf(first,first.length+second.length);
        System.arraycopy(second,0,bytes,first.length,second.length);
        return bytes;
    }

    static byte[] openFile(File file,byte[] key,String id) throws Exception {
        try (RandomAccessFile input=new RandomAccessFile(file,"r")) {
            long length=input.length();
            if (length<IV_SIZE+16 || length>ENCRYPTED_FILE_LIMIT) throw new IOException("Invalid attachment length");
            byte[] ciphertext=new byte[(int)length];
            input.readFully(ciphertext);
            return open(ciphertext,key,"attachment:"+id);
        }
    }

    static void sealFile(File plain,File encrypted,byte[] key,String id) throws Exception {
        sealStream(new FileInputStream(plain),encrypted,key,id);
    }

    static void sealStream(InputStream input,File encrypted,byte[] key,String id) throws Exception {
        try (InputStream in=input; FileOutputStream out=new FileOutputStream(encrypted)) {
            if (in==null) throw new IOException("Unavailable attachment");
            writeEncrypted(in,out,key,id);
        }
    }

    private static void writeEncrypted(InputStream in,FileOutputStream out,byte[] key,String id) throws Exception {
        byte[] iv=random(IV_SIZE);
        Cipher cipher=cipher(Cipher.ENCRYPT_MODE,new SecretKeySpec(key,"AES"),iv,"attachment:"+id);
        byte[] buffer=new byte[32768];
        try {
            out.write(iv);
            long total=0;
            for (int n; (n=in.read(buffer))!=-1;) {
                if ((total+=n)>NotesStore.FILE_LIMIT) throw new IOException("File too large");
                byte[] encryptedPart=cipher.update(buffer,0,n);
                if (encryptedPart!=null) out.write(encryptedPart);
            }
            out.write(cipher.doFinal());
            out.getFD().sync();
        } finally { forget(buffer); }
    }

    static void resealFile(File source,String sourceId,byte[] sourceKey,File target,String targetId,byte[] targetKey) throws Exception {
        byte[] plain=openFile(source,sourceKey,sourceId);
        try (FileOutputStream out=new FileOutputStream(target)) {
            writeEncrypted(new ByteArrayInputStream(plain),out,targetKey,targetId);
        } finally { forget(plain); }
    }

    static String newId() { return UUID.randomUUID().toString(); }
    static final class WrongPassword extends GeneralSecurityException {}
}
