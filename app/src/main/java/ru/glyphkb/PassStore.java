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
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Хранилище Glyph Pass. Все записи лежат одним файлом во внутренней папке приложения
 * и зашифрованы AES-256-GCM. Ключ создан в Android Keystore и не покидает его,
 * поэтому другие приложения и резервные копии прочитать файл не могут.
 */
final class PassStore {
    private static final String ALIAS = "glyphpass";
    // Режим блокировки: 0 = до выключения экрана (но не дольше 12 часов), иначе число минут
    static final long SCREEN_MODE_MAX_MS = 12L * 3600_000L;
    static volatile int lockMinutes = 0;

    // Время, до которого пароли считаются разблокированными (после подтверждения блокировки экрана)
    static volatile long unlockedUntil = 0;

    static boolean isUnlocked() {
        return System.currentTimeMillis() < unlockedUntil;
    }

    static void unlock() {
        long ms = lockMinutes <= 0 ? SCREEN_MODE_MAX_MS : lockMinutes * 60_000L;
        unlockedUntil = System.currentTimeMillis() + ms;
    }

    static void lock() {
        unlockedUntil = 0;
    }

    private final File file;

    PassStore(Context context) {
        file = new File(context.getFilesDir(), "pass.dat");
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

    // Читает и расшифровывает один файл; null, если файла нет или он не читается
    private JSONArray tryRead(File f) {
        if (!f.exists()) return null;
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            byte[] all = buf.toByteArray();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Arrays.copyOf(all, 12)));
            return new JSONArray(new String(cipher.doFinal(all, 12, all.length - 12), "UTF-8"));
        } catch (Exception e) {
            return null;
        }
    }

    private static void copyFile(File from, File to) throws java.io.IOException {
        try (FileInputStream in = new FileInputStream(from); FileOutputStream out = new FileOutputStream(to)) {
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) > 0) out.write(chunk, 0, n);
            out.getFD().sync();
        }
    }

    private synchronized JSONArray load() {
        if (!file.exists()) {
            // основной файл пропал, но есть резервная копия: восстанавливаем
            File bak = new File(file.getParentFile(), "pass.bak");
            JSONArray fromBak = tryRead(bak);
            if (fromBak != null) {
                try { copyFile(bak, file); } catch (Exception ignored) { }
                return fromBak;
            }
            return new JSONArray();
        }
        JSONArray r = tryRead(file);
        if (r == null) r = tryRead(file); // одна повторная попытка на случай временной ошибки чтения
        if (r != null) return r;
        // основной файл не читается: пробуем резервную копию
        File bak = new File(file.getParentFile(), "pass.bak");
        JSONArray fromBak = tryRead(bak);
        // повреждённый файл не удаляем и не перезаписываем, а откладываем в сторону
        file.renameTo(new File(file.getParentFile(), "pass.dat.bad"));
        if (fromBak != null) {
            try { copyFile(bak, file); } catch (Exception ignored) { }
            return fromBak;
        }
        return new JSONArray();
    }

    private synchronized void save(JSONArray list) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = cipher.getIV();
        byte[] data = cipher.doFinal(list.toString().getBytes("UTF-8"));
        File tmp = new File(file.getParentFile(), "pass.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(iv);
            out.write(data);
            out.getFD().sync();
        }
        // перед заменой сохраняем предыдущую рабочую версию как резервную копию
        if (file.exists() && tryRead(file) != null) {
            try { copyFile(file, new File(file.getParentFile(), "pass.bak")); } catch (Exception ignored) { }
        }
        if (!tmp.renameTo(file)) {
            // замена файла не удалась: пишем напрямую (резервная копия уже есть), ошибку пробрасываем наверх
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(iv);
                out.write(data);
                out.getFD().sync();
            } finally {
                tmp.delete();
            }
        }
    }

    synchronized JSONArray all() {
        return load();
    }

    synchronized JSONObject find(String id) {
        JSONArray list = load();
        for (int i = 0; i < list.length(); i++) {
            JSONObject e = list.optJSONObject(i);
            if (e != null && id.equals(e.optString("id"))) return e;
        }
        return null;
    }

    // Запись для этого приложения и логина, если такая уже есть
    synchronized JSONObject match(String pkg, String login) {
        JSONArray list = load();
        for (int i = 0; i < list.length(); i++) {
            JSONObject e = list.optJSONObject(i);
            if (e != null && pkg.equals(e.optString("pkg")) && login.equals(e.optString("login"))) return e;
        }
        return null;
    }

    synchronized void put(String pkg, String label, String login, String password) throws Exception {
        JSONArray list = load();
        JSONArray out = new JSONArray();
        for (int i = 0; i < list.length(); i++) {
            JSONObject e = list.optJSONObject(i);
            if (e != null && !(pkg.equals(e.optString("pkg")) && login.equals(e.optString("login")))) out.put(e);
        }
        JSONObject e = new JSONObject();
        e.put("id", UUID.randomUUID().toString());
        e.put("pkg", pkg);
        e.put("label", label);
        e.put("login", login);
        e.put("password", password);
        out.put(e);
        save(out);
    }

    synchronized void delete(String id) throws Exception {
        JSONArray list = load();
        JSONArray out = new JSONArray();
        for (int i = 0; i < list.length(); i++) {
            JSONObject e = list.optJSONObject(i);
            if (e != null && !id.equals(e.optString("id"))) out.put(e);
        }
        save(out);
    }
}
