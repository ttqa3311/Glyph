package ru.glyphkb;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * История буфера обмена. Хранится одним файлом во внутренней папке приложения
 * и шифруется AES-256-GCM ключом из Android Keystore (отдельным от ключа Glyph Pass).
 */
final class ClipStore {
    private static final String ALIAS = "glyphclip";
    private final File file;
    private final String name;

    ClipStore(Context context) {
        this(context, "clip");
    }

    /** Отдельный зашифрованный файл name.dat (тот же ключ Keystore). */
    ClipStore(Context context, String name) {
        this.name = name;
        file = new File(context.getFilesDir(), name + ".dat");
    }

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(ALIAS)) {
            KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            gen.init(new KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            return gen.generateKey();
        }
        return (SecretKey) ks.getKey(ALIAS, null);
    }

    /** Возвращает JSON истории или пустую строку, если файла нет или он не читается. */
    synchronized String read() {
        if (!file.exists()) return "";
        try (FileInputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            byte[] all = buf.toByteArray();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Arrays.copyOf(all, 12)));
            return new String(cipher.doFinal(all, 12, all.length - 12), "UTF-8");
        } catch (Exception e) {
            file.renameTo(new File(file.getParentFile(), name + ".dat.bad"));
            return "";
        }
    }

    /** Сохраняет JSON. Возвращает false, если записать не удалось. */
    synchronized boolean write(String json) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = cipher.getIV();
            byte[] data = cipher.doFinal(json.getBytes("UTF-8"));
            File tmp = new File(file.getParentFile(), name + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(iv);
                out.write(data);
                out.getFD().sync();
            }
            if (!tmp.renameTo(file)) {
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(iv);
                    out.write(data);
                    out.getFD().sync();
                } finally {
                    tmp.delete();
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
