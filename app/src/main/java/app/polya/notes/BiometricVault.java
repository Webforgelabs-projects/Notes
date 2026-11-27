package app.polya.notes;

import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

final class BiometricVault {
    static final String OPTION = "protectedNoteBiometric";
    static final int AUTHENTICATORS = BiometricManager.Authenticators.BIOMETRIC_STRONG;
    private static final String ALIAS = "notes.vault.biometric.v1";
    private static final byte[] DOMAIN = "notes-vault-biometric-v1".getBytes(StandardCharsets.UTF_8);

    static int availability(Context context) {
        return BiometricManager.from(context).canAuthenticate(AUTHENTICATORS);
    }

    static byte[] wrapped(NotesStore store) {
        return Vault.decode(store.option(OPTION,""));
    }

    static Cipher enroll() throws Exception {
        delete();
        KeyGenParameterSpec.Builder builder=new KeyGenParameterSpec.Builder(ALIAS,
            KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true);
        if (Build.VERSION.SDK_INT>=30) builder.setUserAuthenticationParameters(0,KeyProperties.AUTH_BIOMETRIC_STRONG);
        else builder.setUserAuthenticationValidityDurationSeconds(-1);
        KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        generator.init(builder.build());
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE,generator.generateKey());
        return cipher;
    }

    static Cipher unlock(byte[] envelope) throws Exception {
        if (envelope.length!=60) throw new KeyStoreException("Invalid biometric envelope");
        SecretKey key=(SecretKey)keystore().getKey(ALIAS,null);
        if (key==null) throw new KeyStoreException("Biometric key missing");
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,key,new GCMParameterSpec(128,envelope,0,12));
        return cipher;
    }

    static byte[] wrap(Cipher cipher,byte[] master) throws Exception {
        byte[] iv=cipher.getIV();
        if (iv==null || iv.length!=12) throw new KeyStoreException("Invalid biometric nonce");
        cipher.updateAAD(DOMAIN);
        byte[] data=cipher.doFinal(master);
        byte[] envelope=Arrays.copyOf(iv,iv.length+data.length);
        System.arraycopy(data,0,envelope,iv.length,data.length);
        return envelope;
    }

    static byte[] unwrap(Cipher cipher,byte[] envelope) throws Exception {
        cipher.updateAAD(DOMAIN);
        return cipher.doFinal(envelope,12,envelope.length-12);
    }

    static Cipher authenticatedCipher(BiometricPrompt.AuthenticationResult result) throws KeyStoreException {
        BiometricPrompt.CryptoObject crypto=result.getCryptoObject();
        if (crypto==null || crypto.getCipher()==null) throw new KeyStoreException("Biometric cipher missing");
        return crypto.getCipher();
    }

    private static KeyStore keystore() throws Exception {
        KeyStore keyStore=KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        return keyStore;
    }

    static void delete() throws Exception {
        keystore().deleteEntry(ALIAS);
    }
}
