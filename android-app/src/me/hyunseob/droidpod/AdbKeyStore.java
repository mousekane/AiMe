package me.hyunseob.droidpod;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * AiMe's own ADB identity: an RSA-2048 key pair generated on the phone, plus
 * the owner's lock-screen PIN when they choose to store one.
 *
 * <p>The private key and the PIN never sit on disk in the clear. Both are
 * wrapped with an AES-256-GCM key that lives in the Android Keystore and
 * never leaves it, and the wrapped blobs live in the no-backup directory, so
 * neither a cloud backup nor a device transfer carries them. The public key
 * is not secret and is stored plainly. Nothing here is ever logged.
 */
final class AdbKeyStore {
    private static final String WRAP_ALIAS = "aime_adb_wrap";
    private static final String DIR = "adb";
    private static final String PRIVATE_FILE = "key.bin";
    private static final String PUBLIC_FILE = "pub.bin";
    private static final String PIN_FILE = "pin.bin";
    /** Wrapped-blob layout: version byte, IV length byte, IV, ciphertext. */
    private static final byte BLOB_VERSION = 1;
    private static final int GCM_TAG_BITS = 128;

    private static KeyPair cachedPair;
    private static String cachedFingerprint;

    private AdbKeyStore() {}

    private static File dir(Context ctx) {
        File d = new File(ctx.getNoBackupFilesDir(), DIR);
        if (!d.isDirectory()) d.mkdirs();
        return d;
    }

    private static File file(Context ctx, String name) {
        return new File(dir(ctx), name);
    }

    static synchronized boolean hasKey(Context ctx) {
        return file(ctx, PRIVATE_FILE).isFile() && file(ctx, PUBLIC_FILE).isFile();
    }

    /**
     * The stored key pair, generating and storing one first when asked.
     * Generation happens only from the phone's own settings screen: a remote
     * caller must never be able to mint an identity the owner then approves
     * by reflex. Returns null when there is no key and {@code create} is false.
     */
    static synchronized KeyPair keyPair(Context ctx, boolean create) throws Exception {
        if (cachedPair != null) return cachedPair;
        if (hasKey(ctx)) {
            byte[] pkcs8 = unwrap(read(file(ctx, PRIVATE_FILE)));
            try {
                PrivateKey priv = KeyFactory.getInstance("RSA")
                        .generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
                PublicKey pub = KeyFactory.getInstance("RSA")
                        .generatePublic(new X509EncodedKeySpec(read(file(ctx, PUBLIC_FILE))));
                cachedPair = new KeyPair(pub, priv);
                return cachedPair;
            } finally {
                Arrays.fill(pkcs8, (byte) 0);
            }
        }
        if (!create) return null;
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        KeyPair pair = gen.generateKeyPair();
        byte[] pkcs8 = pair.getPrivate().getEncoded();
        try {
            write(file(ctx, PRIVATE_FILE), wrap(pkcs8));
        } finally {
            Arrays.fill(pkcs8, (byte) 0);
        }
        write(file(ctx, PUBLIC_FILE), pair.getPublic().getEncoded());
        cachedPair = pair;
        cachedFingerprint = null;
        return pair;
    }

    /** MD5 fingerprint of the ADB public-key blob, colon-separated, or "" with no key. */
    static synchronized String fingerprint(Context ctx) {
        if (cachedFingerprint != null) return cachedFingerprint;
        try {
            KeyPair pair = keyPair(ctx, false);
            if (pair == null) return "";
            byte[] digest = MessageDigest.getInstance("MD5")
                    .digest(AdbClient.adbPublicKeyBlob((RSAPublicKey) pair.getPublic()));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                if (sb.length() > 0) sb.append(':');
                sb.append(String.format("%02X", b & 0xff));
            }
            cachedFingerprint = sb.toString();
            return cachedFingerprint;
        } catch (Exception e) {
            return "";
        }
    }

    // ---- The lock-screen PIN ------------------------------------------------

    static synchronized boolean hasPin(Context ctx) {
        return file(ctx, PIN_FILE).isFile();
    }

    /** Stores the PIN wrapped like the private key. Digits only, 4-16 of them. */
    static synchronized void setPin(Context ctx, String pin) throws Exception {
        if (pin == null || !pin.matches("[0-9]{4,16}")) {
            throw new IllegalArgumentException("PIN must be 4-16 digits.");
        }
        byte[] bytes = pin.getBytes(StandardCharsets.UTF_8);
        try {
            write(file(ctx, PIN_FILE), wrap(bytes));
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
        Prefs.setAdbPinSet(ctx, true);
    }

    static synchronized void clearPin(Context ctx) {
        File f = file(ctx, PIN_FILE);
        if (f.exists()) f.delete();
        Prefs.setAdbPinSet(ctx, false);
    }

    /** The stored PIN, or null when none is set. Callers must not log it. */
    static synchronized String pin(Context ctx) {
        try {
            if (!hasPin(ctx)) return null;
            byte[] bytes = unwrap(read(file(ctx, PIN_FILE)));
            try {
                String pin = new String(bytes, StandardCharsets.UTF_8);
                return pin.matches("[0-9]{4,16}") ? pin : null;
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        } catch (Exception e) {
            return null;
        }
    }

    // ---- Wrapping -------------------------------------------------------------

    private static SecretKey wrapKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(WRAP_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(WRAP_ALIAS, null)).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(WRAP_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    private static byte[] wrap(byte[] plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, wrapKey());
        byte[] iv = cipher.getIV();
        byte[] cipherText = cipher.doFinal(plain);
        byte[] out = new byte[2 + iv.length + cipherText.length];
        out[0] = BLOB_VERSION;
        out[1] = (byte) iv.length;
        System.arraycopy(iv, 0, out, 2, iv.length);
        System.arraycopy(cipherText, 0, out, 2 + iv.length, cipherText.length);
        return out;
    }

    private static byte[] unwrap(byte[] blob) throws Exception {
        if (blob.length < 3 || blob[0] != BLOB_VERSION) throw new IllegalStateException("bad blob");
        int ivLen = blob[1] & 0xff;
        if (blob.length < 2 + ivLen) throw new IllegalStateException("bad blob");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, wrapKey(),
                new GCMParameterSpec(GCM_TAG_BITS, blob, 2, ivLen));
        return cipher.doFinal(blob, 2 + ivLen, blob.length - 2 - ivLen);
    }

    private static byte[] read(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] out = new byte[(int) f.length()];
            int off = 0;
            while (off < out.length) {
                int n = in.read(out, off, out.length - off);
                if (n < 0) break;
                off += n;
            }
            return off == out.length ? out : Arrays.copyOf(out, off);
        }
    }

    private static void write(File f, byte[] bytes) throws Exception {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) {
            // Same directory, so this is a filesystem oddity; fall back to a direct write.
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(bytes);
                out.getFD().sync();
            }
            tmp.delete();
        }
    }

}
