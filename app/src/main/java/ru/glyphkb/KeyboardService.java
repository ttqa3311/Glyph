package ru.glyphkb;

import android.Manifest;
import android.content.ClipDescription;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.widget.Toast;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.SoundPool;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import java.io.DataOutputStream;
import android.net.Uri;
import android.os.Build;
import android.util.Base64;
import android.view.inputmethod.InputContentInfo;
import java.io.File;
import java.io.FileOutputStream;
import android.graphics.drawable.ColorDrawable;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.content.SharedPreferences;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

public class KeyboardService extends InputMethodService {
    private final Handler ui = new Handler(Looper.getMainLooper());

    private WebView web;
    private boolean overlay = false;
    private int heightPct = 100;
    private int baseHeight = 0;
    private SpeechRecognizer recognizer;

    // --- звук нажатия ---
    private SoundPool sounds;
    private final int[] soundIds = new int[4];
    private volatile boolean muteSilent = false;

    // --- буфер обмена ---
    private boolean clipOn = true;
    private boolean clipImgOn = true;
    private final java.util.concurrent.ExecutorService imgExec = java.util.concurrent.Executors.newSingleThreadExecutor();
    private ClipboardManager.OnPrimaryClipChangedListener clipListener;
    private BroadcastReceiver screenOff;

    // --- Glyph Pass ---
    static KeyboardService current;
    static boolean openPassPending = false;
    private PassStore store;
    private boolean offerEnabled = true;
    private String currentPackage = "";
    private boolean secure = false; // поле пароля
    private String pendingLogin = "", pendingPkg = "";
    private long pendingAt = 0;
    private String offerPkg, offerLogin, offerPassword, offerLabel;

    private PassStore store() {
        if (store == null) store = new PassStore(this);
        return store;
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("pass_prefs", MODE_PRIVATE);
    }

    private static boolean isPasswordField(EditorInfo info) {
        if (info == null) return false;
        int cls = info.inputType & EditorInfo.TYPE_MASK_CLASS;
        int var = info.inputType & EditorInfo.TYPE_MASK_VARIATION;
        if (cls == EditorInfo.TYPE_CLASS_TEXT) {
            return var == EditorInfo.TYPE_TEXT_VARIATION_PASSWORD
                    || var == EditorInfo.TYPE_TEXT_VARIATION_WEB_PASSWORD
                    || var == EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        }
        if (cls == EditorInfo.TYPE_CLASS_NUMBER) return var == EditorInfo.TYPE_NUMBER_VARIATION_PASSWORD;
        return false;
    }

    private static boolean isLoginCandidate(EditorInfo info) {
        if (info == null || isPasswordField(info)) return false;
        if ((info.inputType & EditorInfo.TYPE_MASK_CLASS) != EditorInfo.TYPE_CLASS_TEXT) return false;
        return (info.inputType & EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE) == 0;
    }

    private String readField(InputConnection c) {
        CharSequence b = c.getTextBeforeCursor(300, 0);
        CharSequence a = c.getTextAfterCursor(300, 0);
        return (b == null ? "" : b.toString()) + (a == null ? "" : a.toString());
    }

    private String appLabel(String pkg) {
        try {
            return getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    // Вызывается после подтверждения блокировки экрана
    // Картинка, выбранная в системном выборе для редактора стикеров
    static void onPicked(final String dataUrl) {
        final KeyboardService s = current;
        if (s != null && s.web != null) {
            s.ui.post(() -> s.js("window.edPicked && edPicked(" + JSONObject.quote(dataUrl) + ")"));
        }
    }

    static void onUnlocked() {
        KeyboardService s = current;
        if (s != null && s.web != null) {
            openPassPending = false;
            s.ui.post(() -> s.js("window.openPass && openPass()"));
        } else {
            openPassPending = true;
        }
    }

    // Когда пользователь нажал «ввод» в поле пароля, предлагаем сохранить логин и пароль
    private void maybeOfferSave() {
        EditorInfo info = getCurrentInputEditorInfo();
        InputConnection c = getCurrentInputConnection();
        if (!offerEnabled || c == null || !isPasswordField(info)) return;
        String password = readField(c);
        if (password.isEmpty()) return;
        String pkg = info.packageName == null ? "" : info.packageName;
        if (prefs().getStringSet("never", new HashSet<>()).contains(pkg)) return;
        boolean fresh = pkg.equals(pendingPkg) && System.currentTimeMillis() - pendingAt < 5 * 60_000L;
        String login = fresh ? pendingLogin : "";
        boolean update = false;
        try {
            JSONObject saved = store().match(pkg, login);
            if (saved != null) {
                if (password.equals(saved.optString("password"))) return; // уже сохранён
                update = true;
            }
        } catch (Exception ignored) { }
        offerPkg = pkg;
        offerLogin = login;
        offerPassword = password;
        offerLabel = appLabel(pkg);
        js("window.passOffer && passOffer(" + JSONObject.quote(offerLabel) + ","
                + JSONObject.quote(login) + "," + update + ")");
        ui.removeCallbacks(offerExpire);
        ui.postDelayed(offerExpire, 25_000L);
    }

    private void answerOffer(String answer) {
        if ("save".equals(answer) && offerPassword != null) {
            try {
                store().put(offerPkg, offerLabel, offerLogin, offerPassword);
                Toast.makeText(this, "Сохранено в Glyph Pass", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "Не удалось сохранить", Toast.LENGTH_SHORT).show();
            }
        } else if ("never".equals(answer) && offerPkg != null) {
            Set<String> never = new HashSet<>(prefs().getStringSet("never", new HashSet<>()));
            never.add(offerPkg);
            prefs().edit().putStringSet("never", never).apply();
        }
        ui.removeCallbacks(offerExpire);
        offerPassword = null;
        offerLogin = null;
        offerPkg = null;
        offerLabel = null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        current = this;
        PassStore.lockMinutes = prefs().getInt("lockmin", 0);
        // Glyph Pass блокируется при выключении экрана, если выбран такой режим
        screenOff = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (PassStore.lockMinutes <= 0) PassStore.lock();
            }
        };
        registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        // история буфера обмена: слушаем копирование, пока клавиатура жива
        clipListener = () -> {
            if (!clipOn || secure) return;
            if (clipIsImage()) { captureClipImage(); return; }
            String t = currentClipText();
            if (t != null) js("window.clipAdd && clipAdd(" + JSONObject.quote(t) + ")");
        };
        ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).addPrimaryClipChangedListener(clipListener);
    }

    private ClipStore clipStoreInstance;

    private ClipStore clipStore() {
        if (clipStoreInstance == null) clipStoreInstance = new ClipStore(this);
        return clipStoreInstance;
    }

    // Текст из буфера. Содержимое, которое приложение пометило как чувствительное (пароли), не берём.
    private String currentClipText() {
        try {
            ClipData d = ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).getPrimaryClip();
            if (d == null || d.getItemCount() == 0) return null;
            if (clipIsImage()) return null;
            ClipDescription desc = ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).getPrimaryClipDescription();
            if (desc != null && desc.getExtras() != null
                    && desc.getExtras().getBoolean("android.content.extra.IS_SENSITIVE", false)) return null;
            CharSequence t = d.getItemAt(0).coerceToText(this);
            if (t == null) return null;
            String s = t.toString();
            return s.trim().isEmpty() || s.length() > 8000000 ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    // ---- Картинки из буфера обмена (до 15 штук, закрытая папка приложения) ----
    private static final int CIMG_MAX = 15;
    private static final int CIMG_BYTES = 6 * 1024 * 1024;

    private boolean clipIsImage() {
        try {
            ClipDescription desc = ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).getPrimaryClipDescription();
            return desc != null && desc.hasMimeType("image/*");
        } catch (Exception e) {
            return false;
        }
    }

    private boolean clipSensitive() {
        try {
            ClipDescription desc = ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).getPrimaryClipDescription();
            return desc != null && desc.getExtras() != null
                    && desc.getExtras().getBoolean("android.content.extra.IS_SENSITIVE", false);
        } catch (Exception e) {
            return false;
        }
    }

    private File cimgDir() {
        File d = new File(getFilesDir(), "clipimg");
        d.mkdirs();
        return d;
    }

    private boolean cimgOk(String id) {
        return id != null && id.matches("c[0-9]{10,16}_[0-9a-f]{1,8}\\.(png|jpg)");
    }

    private File[] cimgFiles() {
        File[] f = cimgDir().listFiles((dir, name) -> cimgOk(name));
        if (f == null) return new File[0];
        java.util.Arrays.sort(f, (a, b) -> a.getName().compareTo(b.getName()));
        return f;
    }

    private void cimgRemove(String id) {
        File d = cimgDir();
        new File(d, id).delete();
        new File(d, id.substring(0, id.lastIndexOf('.')) + ".t").delete();
    }

    private void captureClipImage() {
        if (!clipImgOn || secure || clipSensitive()) return;
        final Uri u;
        try {
            ClipData d = ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).getPrimaryClip();
            if (d == null || d.getItemCount() == 0) return;
            u = d.getItemAt(0).getUri();
        } catch (Exception e) {
            return;
        }
        if (u == null) return;
        imgExec.execute(() -> {
            try { saveClipImage(u); } catch (Throwable ignored) { }
        });
    }

    private void saveClipImage(Uri u) throws Exception {
        String type = getContentResolver().getType(u);
        if (type == null || !type.startsWith("image/")) return;
        byte[] data;
        try (java.io.InputStream in = getContentResolver().openInputStream(u)) {
            if (in == null) return;
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > CIMG_BYTES) return;
            }
            data = buf.toByteArray();
        }
        if (data.length < 16) return;
        boolean png = "image/png".equals(type);
        boolean jpg = "image/jpeg".equals(type) || "image/jpg".equals(type);
        if (!png && !jpg) { // gif, webp, heic и др.: перекодируем в PNG
            android.graphics.Bitmap b = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, null);
            if (b == null) return;
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o);
            b.recycle();
            data = o.toByteArray();
            png = true;
        }
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(data, 0, data.length);
        String h = Long.toHexString(crc.getValue());
        for (File f : cimgFiles()) {
            if (f.getName().contains("_" + h + ".")) return; // такая картинка уже есть
        }
        String thumb = cimgThumb(data, png);
        if (thumb == null) return;
        String base = "c" + System.currentTimeMillis() + "_" + h;
        try (FileOutputStream out = new FileOutputStream(new File(cimgDir(), base + (png ? ".png" : ".jpg")))) {
            out.write(data);
        }
        try (FileOutputStream out = new FileOutputStream(new File(cimgDir(), base + ".t"))) {
            out.write(thumb.getBytes("UTF-8"));
        }
        File[] all = cimgFiles();
        for (int n = 0; n < all.length - CIMG_MAX; n++) cimgRemove(all[n].getName());
        ui.post(() -> js("window.clipImgAdded && clipImgAdded()"));
    }

    private String cimgThumb(byte[] data, boolean png) {
        android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        int s = 1;
        while (o.outWidth / (s * 2) >= 256 && o.outHeight / (s * 2) >= 256) s *= 2;
        o = new android.graphics.BitmapFactory.Options();
        o.inSampleSize = s;
        android.graphics.Bitmap b = android.graphics.BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (b == null) return null;
        float k = Math.min(1f, 160f / Math.max(b.getWidth(), b.getHeight()));
        android.graphics.Bitmap t = android.graphics.Bitmap.createScaledBitmap(b,
                Math.max(1, Math.round(b.getWidth() * k)), Math.max(1, Math.round(b.getHeight() * k)), true);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        t.compress(png ? android.graphics.Bitmap.CompressFormat.PNG : android.graphics.Bitmap.CompressFormat.JPEG, 80, out);
        String r = "data:" + (png ? "image/png" : "image/jpeg") + ";base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        if (t != b) t.recycle();
        b.recycle();
        return r;
    }

    // Наборы звуков: длительность, затухающие синусоиды {частота, затухание, громкость, падение тона}, щелчок {затухание, громкость}
    private static final double[] SND_LEN = {0.09, 0.12, 0.08, 0.07, 0.16};
    private static final double[][][] SND_P = {
        {{190.0, 50.0, 0.75, 0.0}, {540.0, 85.0, 0.35, 0.0}},
        {{1100.0, 38.0, 0.55, 14.0}, {1650.0, 48.0, 0.25, 14.0}},
        {{760.0, 115.0, 0.6, 0.0}, {1750.0, 150.0, 0.3, 0.0}},
        {{3100.0, 230.0, 0.25, 0.0}, {150.0, 60.0, 0.55, 0.0}},
        {{2650.0, 30.0, 0.4, 0.0}, {3950.0, 36.0, 0.2, 0.0}}};
    private static final double[][] SND_NZ = {{700.0, 0.12}, {900.0, 0.05}, {420.0, 0.15}, {260.0, 0.5}, {800.0, 0.06}};
    private static final double[] KIND_F = {1, .75, 1.25, .6}, KIND_D = {1, 1, 1, .8}, KIND_A = {1, 1.05, .95, 1.1};
    private int soundSet = 0;

    private static byte[] tickWav(int set, int kind) {
        final int sr = 44100, n = (int) (sr * SND_LEN[set]);
        long seed = 12345;
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try {
            DataOutputStream o = new DataOutputStream(bytes);
            int dataLen = n * 2;
            o.writeBytes("RIFF"); o.writeInt(Integer.reverseBytes(36 + dataLen)); o.writeBytes("WAVEfmt ");
            o.writeInt(Integer.reverseBytes(16)); o.writeShort(Short.reverseBytes((short) 1)); o.writeShort(Short.reverseBytes((short) 1));
            o.writeInt(Integer.reverseBytes(sr)); o.writeInt(Integer.reverseBytes(sr * 2));
            o.writeShort(Short.reverseBytes((short) 2)); o.writeShort(Short.reverseBytes((short) 16));
            o.writeBytes("data"); o.writeInt(Integer.reverseBytes(dataLen));
            for (int i = 0; i < n; i++) {
                double t = (double) i / sr;
                seed = (seed * 1664525L + 1013904223L) & 0xFFFFFFFFL;
                double nz = seed / 4294967296.0 * 2 - 1, v = 0;
                for (double[] p : SND_P[set]) {
                    double ff = p[0] * KIND_F[kind];
                    double ph = p[3] != 0 ? 2 * Math.PI * ff * (1 - Math.exp(-p[3] * t)) / p[3] : 2 * Math.PI * ff * t;
                    v += Math.exp(-t * p[1] * KIND_D[kind]) * Math.sin(ph) * p[2];
                }
                v += Math.exp(-t * SND_NZ[set][0]) * nz * SND_NZ[set][1];
                v = Math.max(-1, Math.min(1, v * .9 * KIND_A[kind]));
                o.writeShort(Short.reverseBytes((short) Math.round(v * 32000)));
            }
        } catch (Exception ignored) { }
        return bytes.toByteArray();
    }

    private void initSounds() {
        if (sounds != null) return;
        try {
            SoundPool pool = new SoundPool.Builder().setMaxStreams(4)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .build();
            for (int k = 0; k < 4; k++) {
                File f = new File(getCacheDir(), "tick" + soundSet + "_" + k + ".wav");
                try (FileOutputStream out = new FileOutputStream(f)) { out.write(tickWav(soundSet, k)); }
                soundIds[k] = pool.load(f.getPath(), 1);
            }
            sounds = pool;
        } catch (Exception e) {
            sounds = null;
        }
    }

    @Override
    public void onStartInput(EditorInfo info, boolean restarting) {
        super.onStartInput(info, restarting);
        String newPkg = info == null || info.packageName == null ? "" : info.packageName;
        // перешли в другое приложение: временный пароль и логин больше не нужны
        if (offerPassword != null && !newPkg.equals(offerPkg)) clearOffer();
        if (!newPkg.equals(currentPackage)) { pendingLogin = ""; pendingPkg = ""; }
        currentPackage = newPkg;
        secure = isPasswordField(info);
        js("window.setSecure && setSecure(" + secure + ")");
    }

    // Запоминаем содержимое поля логина, когда фокус уходит в поле пароля
    @Override
    public void onFinishInput() {
        InputConnection c = getCurrentInputConnection();
        EditorInfo info = getCurrentInputEditorInfo();
        if (c != null && isLoginCandidate(info)) {
            String t = readField(c).trim();
            if (!t.isEmpty() && t.length() <= 120) {
                pendingLogin = t;
                pendingPkg = info.packageName == null ? "" : info.packageName;
                pendingAt = System.currentTimeMillis();
            }
        }
        super.onFinishInput();
    }

    @Override
    public View onCreateInputView() {
        web = new WebView(this);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                refreshCaps();
            }

            // Внутри клавиатуры можно открыть только свою страницу; любые переходы на другие адреса блокируются
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                return !isOwnPage(request.getUrl() == null ? null : request.getUrl().toString());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return !isOwnPage(url);
            }
        });
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true); // чтобы настройки сохранялись; пароли в нём не хранятся
        // файлы устройства страница читать не должна (assets при этом по-прежнему доступны)
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.getSettings().setAllowFileAccessFromFileURLs(false);
        web.getSettings().setAllowUniversalAccessFromFileURLs(false);
        web.setBackgroundColor(Color.TRANSPARENT); // Liquid Glass: за клавишами нет подложки
        if (getWindow() != null && getWindow().getWindow() != null) {
            getWindow().getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        web.addJavascriptInterface(new Bridge(), "Android");
        initSounds();
        web.loadUrl("file:///android_asset/keyboard.html");

        // пропорции как на образце: высота 0,8 ширины, но не больше 55% экрана
        DisplayMetrics screen = getResources().getDisplayMetrics();
        baseHeight = Math.round(Math.min(screen.widthPixels * 0.8f, screen.heightPixels * 0.55f));
        int height = Math.round(baseHeight * heightPct / 100f);
        FrameLayout root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, height));
        return root;
    }

    // Не разворачивать на весь экран в горизонтальной ориентации
    @Override
    public boolean onEvaluateFullscreenMode() {
        return false;
    }

    // Режим «поверх приложения»: экран приложения не сдвигается, клавиатура лежит поверх него
    @Override
    public void onComputeInsets(InputMethodService.Insets outInsets) {
        super.onComputeInsets(outInsets);
        if (overlay && getWindow() != null && getWindow().getWindow() != null) {
            outInsets.contentTopInsets = getWindow().getWindow().getDecorView().getHeight();
        }
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        secure = isPasswordField(info);
        js("window.setSecure && setSecure(" + secure + ")");
        // Сначала возвращаем основную раскладку и перерисовываем WebView, чтобы картинка не отставала от областей нажатия
        js("window.onShow && onShow(" + restarting + ")");
        if (openPassPending) {
            openPassPending = false;
            js("window.openPass && openPass()");
        }
        refreshCaps();
        repaintWeb();
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        js("window.onHide && onHide()");
        super.onFinishInputView(finishingInput);
    }

    @Override
    public void onWindowShown() {
        super.onWindowShown();
        js("window.syncShow && syncShow()");
        repaintWeb();
    }

    @Override
    public void onWindowHidden() {
        js("window.onHide && onHide()");
        super.onWindowHidden();
    }

    // WebView внутри окна клавиатуры после скрытия может остаться со старым кадром: просим перерисовать несколько раз
    private void repaintWeb() {
        if (web == null) return;
        web.invalidate();
        ui.postDelayed(() -> { if (web != null) web.invalidate(); }, 60);
        ui.postDelayed(() -> { if (web != null) web.invalidate(); }, 250);
    }

    @Override
    public void onUpdateSelection(int oldStart, int oldEnd, int newStart, int newEnd,
                                  int candidatesStart, int candidatesEnd) {
        super.onUpdateSelection(oldStart, oldEnd, newStart, newEnd, candidatesStart, candidatesEnd);
        refreshCaps();
    }

    // Заглавная буква там, где её просит поле ввода
    private void refreshCaps() {
        InputConnection c = getCurrentInputConnection();
        EditorInfo info = getCurrentInputEditorInfo();
        if (web == null || c == null || info == null) return;
        boolean on = c.getCursorCapsMode(info.inputType) != 0;
        web.evaluateJavascript("window.setCaps && setCaps(" + on + ")", null);
    }

    // Какие типы картинок принимает текущее поле (стикеры, GIF)
    private boolean fieldAccepts(EditorInfo info, String mime) {
        java.util.List<String> types = new java.util.ArrayList<>();
        try {
            String[] t = (String[]) EditorInfo.class.getField("contentMimeTypes").get(info);
            if (t != null) java.util.Collections.addAll(types, t);
        } catch (Throwable ignored) { }
        if (info.extras != null) {
            for (String k : new String[]{
                    "androidx.core.view.inputmethod.EditorInfoCompat.CONTENT_MIME_TYPES",
                    "android.support.v13.view.inputmethod.EditorInfoCompat.CONTENT_MIME_TYPES"}) {
                String[] t = info.extras.getStringArray(k);
                if (t != null) java.util.Collections.addAll(types, t);
            }
        }
        for (String t : types) {
            if (ClipDescription.compareMimeTypes(mime, t)) return true;
        }
        return false;
    }

    private void deliverImage(final byte[] data, final String mime, final String fallback) {
        final String ext = "image/jpeg".equals(mime) ? ".jpg" : ".png";
        ui.post(() -> {
            InputConnection c = getCurrentInputConnection();
            EditorInfo info = getCurrentInputEditorInfo();
            if (c == null) return;
            boolean ok = false;
            try {
                if (!secure && Build.VERSION.SDK_INT >= 25 && info != null && fieldAccepts(info, mime)) {
                    File dir = new File(getCacheDir(), "stickers");
                    dir.mkdirs();
                    File[] old = dir.listFiles();
                    if (old != null) {
                        for (File f : old) {
                            if (System.currentTimeMillis() - f.lastModified() > 3600000L) f.delete();
                        }
                    }
                    File file = new File(dir, "s" + System.currentTimeMillis() + ext);
                    try (FileOutputStream out = new FileOutputStream(file)) {
                        out.write(data);
                    }
                    Uri uri = new Uri.Builder().scheme("content")
                            .authority(StickerProvider.AUTHORITY).appendPath(file.getName()).build();
                    InputContentInfo content = new InputContentInfo(uri,
                            new ClipDescription("sticker", new String[]{mime}));
                    ok = c.commitContent(content,
                            InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null);
                }
            } catch (Exception ignored) { }
            if (!ok) {
                if (fallback != null && !fallback.isEmpty() && !secure) c.commitText(fallback, 1);
                else Toast.makeText(KeyboardService.this, "Приложение не принимает картинки", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private File galDir() {
        File d = new File(getFilesDir(), "gallery");
        d.mkdirs();
        return d;
    }

    private boolean galOk(String id) {
        return id != null && id.matches("g[0-9]{10,16}\\.(png|jpg)");
    }

    // файлы галереи от старых к новым (имя содержит время)
    private File[] galFiles() {
        File[] f = galDir().listFiles((dir, name) -> galOk(name));
        if (f == null) return new File[0];
        java.util.Arrays.sort(f, (a, b) -> a.getName().compareTo(b.getName()));
        return f;
    }

    private void galRemove(String id) {
        File d = galDir();
        new File(d, id).delete();
        new File(d, id.substring(0, id.lastIndexOf('.')) + ".t").delete();
    }

    private static byte[] readAll(File f) throws java.io.IOException {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            return buf.toByteArray();
        }
    }

    private final java.util.HashMap<String, ClipStore> dataStores = new java.util.HashMap<>();

    private synchronized ClipStore dataStore(String name) {
        if (!"phr".equals(name) && !"rpl".equals(name)) return null;
        ClipStore s = dataStores.get(name);
        if (s == null) {
            s = new ClipStore(this, name);
            dataStores.put(name, s);
        }
        return s;
    }

    private static boolean isOwnPage(String url) {
        return url != null && (url.equals(PAGE_URL) || url.startsWith(PAGE_URL + "#") || url.startsWith(PAGE_URL + "?"));
    }

    private static final String PAGE_URL = "file:///android_asset/keyboard.html";

    // Временные данные предложения «Сохранить пароль»: удаляются сразу после ответа, по таймеру, при смене приложения и при выходе
    private final Runnable offerExpire = this::clearOffer;

    private void clearOffer() {
        ui.removeCallbacks(offerExpire);
        offerPassword = null;
        offerLogin = null;
        offerPkg = null;
        offerLabel = null;
        pendingLogin = "";
        pendingPkg = "";
        js("window.passOfferClear && passOfferClear()");
    }

    private void js(String code) {
        if (web != null) web.evaluateJavascript(code, null);
    }

    private void destroyVoice() {
        if (recognizer != null) {
            recognizer.destroy();
            recognizer = null;
        }
        js("window.voiceState && voiceState(false)");
    }

    // Голосовой ввод через системное распознавание речи; разрешение на микрофон выдаётся в приложении
    private void startVoice(String tag) {
        if (secure) {
            Toast.makeText(this, "В поле пароля голосовой ввод отключён", Toast.LENGTH_SHORT).show();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Intent open = new Intent(this, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            open.putExtra("mic", true);
            startActivity(open);
            Toast.makeText(this, "Разрешите микрофон в приложении клавиатуры", Toast.LENGTH_LONG).show();
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "На устройстве нет службы распознавания речи", Toast.LENGTH_LONG).show();
            return;
        }
        destroyVoice();
        recognizer = SpeechRecognizer.createSpeechRecognizer(this);
        recognizer.setRecognitionListener(new RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) { js("window.voiceState && voiceState(true)"); }
            @Override public void onBeginningOfSpeech() { }
            @Override public void onRmsChanged(float rmsdB) { }
            @Override public void onBufferReceived(byte[] buffer) { }
            @Override public void onEndOfSpeech() { }
            @Override public void onPartialResults(Bundle partialResults) { }
            @Override public void onEvent(int eventType, Bundle params) { }

            @Override
            public void onResults(Bundle results) {
                java.util.ArrayList<String> list =
                        results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                InputConnection c = getCurrentInputConnection();
                if (c != null && list != null && !list.isEmpty()) c.commitText(list.get(0) + " ", 1);
                destroyVoice();
            }

            @Override
            public void onError(int error) {
                String msg = null;
                if (error == SpeechRecognizer.ERROR_NO_MATCH) msg = "Не расслышал, попробуйте ещё раз";
                else if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) msg = "Ничего не услышал";
                else if (error == SpeechRecognizer.ERROR_NETWORK
                        || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) msg = "Для распознавания нужен интернет";
                else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) msg = "Нет доступа к микрофону";
                else if (error != SpeechRecognizer.ERROR_CLIENT) msg = "Ошибка распознавания: " + error;
                if (msg != null) Toast.makeText(KeyboardService.this, msg, Toast.LENGTH_SHORT).show();
                destroyVoice();
            }
        });
        Intent listen = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        listen.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        listen.putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag);
        recognizer.startListening(listen);
    }

    @Override
    public void onDestroy() {
        clearOffer();
        imgExec.shutdownNow();
        if (current == this) current = null;
        destroyVoice();
        try { if (screenOff != null) unregisterReceiver(screenOff); } catch (Exception ignored) { }
        try { if (clipListener != null) ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE)).removePrimaryClipChangedListener(clipListener); } catch (Exception ignored) { }
        if (sounds != null) { sounds.release(); sounds = null; }
        super.onDestroy();
    }

    private class Bridge {
        @JavascriptInterface
        public void copy(final String text) {
            ui.post(() -> ((ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                    .setPrimaryClip(ClipData.newPlainText("glyph", text)));
        }

        @JavascriptInterface
        public void openUrl(final String url) {
            ui.post(() -> {
                try {
                    if (!url.startsWith("https://") && !url.startsWith("http://")) return;
                    Intent open = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                    open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(open);
                } catch (Exception e) {
                    Toast.makeText(KeyboardService.this, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show();
                }
            });
        }

        // ---- Glyph Pass: в JS уходят только названия и логины, пароли остаются в приложении ----
        @JavascriptInterface
        public void setPassOffer(final boolean on) { offerEnabled = on; }

        @JavascriptInterface
        public String passStatus() {
            boolean secureLock = ((android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE)).isDeviceSecure();
            long left = PassStore.lockMinutes <= 0 ? 0 : Math.max(0, (PassStore.unlockedUntil - System.currentTimeMillis()) / 1000);
            // пока Pass заблокирован, хранилище не расшифровываем; число записей отдаём только после разблокировки
            int count = secureLock && PassStore.isUnlocked() ? store().all().length() : -1;
            return "{\"secure\":" + secureLock + ",\"unlocked\":" + (secureLock && PassStore.isUnlocked())
                    + ",\"count\":" + count + ",\"left\":" + left + "}";
        }

        @JavascriptInterface
        public void passUnlock() {
            ui.post(() -> {
                Intent open = new Intent(KeyboardService.this, UnlockActivity.class);
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(open);
            });
        }

        @JavascriptInterface
        public String passList() {
            if (!PassStore.isUnlocked()) return "[]";
            JSONArray out = new JSONArray();
            JSONArray all = store().all();
            try {
                for (int i = 0; i < all.length(); i++) {
                    JSONObject e = all.getJSONObject(i);
                    JSONObject item = new JSONObject();
                    item.put("id", e.optString("id"));
                    item.put("pkg", e.optString("pkg"));
                    item.put("label", e.optString("label"));
                    item.put("login", e.optString("login"));
                    item.put("here", e.optString("pkg").equals(currentPackage));
                    out.put(item);
                }
            } catch (Exception ignored) { }
            return out.toString();
        }

        @JavascriptInterface
        public void passFill(final String id, final String what) {
            ui.post(() -> {
                InputConnection c = getCurrentInputConnection();
                if (c == null || !PassStore.isUnlocked()) return;
                JSONObject e = store().find(id);
                if (e == null) return;
                // запись подходит только для того приложения, в котором она сохранена
                if (!e.optString("pkg").equals(currentPackage)) {
                    Toast.makeText(KeyboardService.this, "Эта запись сохранена для другого приложения", Toast.LENGTH_SHORT).show();
                    return;
                }
                boolean pw = !"login".equals(what);
                if (pw && !secure) {
                    Toast.makeText(KeyboardService.this, "Пароль вставляется только в поле пароля", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!pw && secure) {
                    Toast.makeText(KeyboardService.this, "Логин вставляется в обычное поле", Toast.LENGTH_SHORT).show();
                    return;
                }
                c.commitText(e.optString(pw ? "password" : "login"), 1);
            });
        }

        @JavascriptInterface
        public void passDelete(final String id) {
            if (!PassStore.isUnlocked()) return; // синхронно: список в JS сразу перечитывается
            try {
                store().delete(id);
            } catch (Exception e) {
                ui.post(() -> Toast.makeText(KeyboardService.this, "Не удалось удалить запись", Toast.LENGTH_SHORT).show());
            }
        }

        @JavascriptInterface
        public void passAnswer(final String answer) { ui.post(() -> answerOffer(answer)); }

        @JavascriptInterface
        public void startVoice(final String tag) { ui.post(() -> KeyboardService.this.startVoice(tag)); }

        @JavascriptInterface
        public void stopVoice() {
            ui.post(() -> { if (recognizer != null) recognizer.stopListening(); });
        }

        @JavascriptInterface
        public void toast(final String text) {
            ui.post(() -> Toast.makeText(KeyboardService.this, text, Toast.LENGTH_SHORT).show());
        }

        // Текст поля: выделенный фрагмент или всё поле
        @JavascriptInterface
        public String fieldText() {
            InputConnection c = getCurrentInputConnection();
            if (c == null || secure) return ""; // текст пароля никуда не передаётся
            CharSequence sel = c.getSelectedText(0);
            if (sel != null && sel.length() > 0) return sel.toString();
            CharSequence before = c.getTextBeforeCursor(2000, 0);
            CharSequence after = c.getTextAfterCursor(2000, 0);
            return (before == null ? "" : before.toString()) + (after == null ? "" : after.toString());
        }

        @JavascriptInterface
        public void replaceField(final String text) {
            ui.post(() -> {
                InputConnection c = getCurrentInputConnection();
                if (c == null || secure) return;
                CharSequence sel = c.getSelectedText(0);
                if (sel == null || sel.length() == 0) {
                    CharSequence before = c.getTextBeforeCursor(2000, 0);
                    CharSequence after = c.getTextAfterCursor(2000, 0);
                    c.deleteSurroundingText(before == null ? 0 : before.length(),
                            after == null ? 0 : after.length());
                }
                c.commitText(text, 1);
            });
        }

        // PNG-стикер; если приложение картинки не принимает, вставляется сам эмодзи
        @JavascriptInterface
        public void sendSticker(final String base64, final String fallback) {
            sendImage(base64, "image/png", fallback);
        }

        // принимает ли текущее поле такой тип картинок (image/png, image/jpeg)
        @JavascriptInterface
        public boolean acceptsMime(final String mime) {
            if (Build.VERSION.SDK_INT < 25) return false;
            EditorInfo info = getCurrentInputEditorInfo();
            return info != null && !secure && fieldAccepts(info, "image/jpeg".equals(mime) ? "image/jpeg" : "image/png");
        }

        // фото (JPEG) или стикер (PNG) из редактора; если приложение картинку не принимает, вставляется текст
        @JavascriptInterface
        public void sendImage(final String base64, final String mimeIn, final String fallback) {
            final String mime = "image/jpeg".equals(mimeIn) ? "image/jpeg" : "image/png";
            byte[] data;
            try {
                data = Base64.decode(base64, Base64.DEFAULT);
            } catch (Exception e) {
                return;
            }
            deliverImage(data, mime, fallback);
        }

        // ---- Галерея: последние фото и стикеры из редактора (папка приложения, 30 штук) ----
        @JavascriptInterface
        public boolean galSave(final String base64, final String mimeIn, final String thumb) {
            try {
                String ext = "image/jpeg".equals(mimeIn) ? ".jpg" : ".png";
                File d = galDir();
                String base = "g" + System.currentTimeMillis();
                try (FileOutputStream out = new FileOutputStream(new File(d, base + ext))) {
                    out.write(Base64.decode(base64, Base64.DEFAULT));
                }
                try (FileOutputStream out = new FileOutputStream(new File(d, base + ".t"))) {
                    out.write(thumb.getBytes("UTF-8"));
                }
                File[] all = galFiles();
                for (int n = 0; n < all.length - 30; n++) galRemove(all[n].getName());
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public String galList() {
            StringBuilder sb = new StringBuilder("[");
            File[] all = galFiles();
            for (int n = all.length - 1; n >= 0; n--) {
                String name = all[n].getName();
                String thumb = "";
                try {
                    thumb = new String(readAll(new File(galDir(), name.substring(0, name.lastIndexOf('.')) + ".t")), "UTF-8");
                } catch (Exception ignored) { }
                if (sb.length() > 1) sb.append(',');
                sb.append("{\"id\":").append(JSONObject.quote(name))
                  .append(",\"mime\":").append(JSONObject.quote(name.endsWith(".jpg") ? "image/jpeg" : "image/png"))
                  .append(",\"thumb\":").append(JSONObject.quote(thumb)).append('}');
            }
            return sb.append(']').toString();
        }

        @JavascriptInterface
        public void galSend(final String id) {
            if (!galOk(id)) return;
            try {
                deliverImage(readAll(new File(galDir(), id)), id.endsWith(".jpg") ? "image/jpeg" : "image/png", "");
            } catch (Exception ignored) { }
        }

        // Полная картинка для редактора: из буфера или из галереи (data: URL)
        @JavascriptInterface
        public String cimgGet(final String id) {
            if (secure || !cimgOk(id)) return "";
            try {
                return "data:" + (id.endsWith(".jpg") ? "image/jpeg" : "image/png") + ";base64,"
                        + Base64.encodeToString(readAll(new File(cimgDir(), id)), Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public String galGet(final String id) {
            if (secure || !galOk(id)) return "";
            try {
                return "data:" + (id.endsWith(".jpg") ? "image/jpeg" : "image/png") + ";base64,"
                        + Base64.encodeToString(readAll(new File(galDir(), id)), Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        // Выбор картинки с телефона (системный выбор файла)
        @JavascriptInterface
        public void pickImage() {
            if (secure) return;
            ui.post(() -> {
                Intent open = new Intent(KeyboardService.this, PickActivity.class);
                open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(open);
            });
        }

        // ---- Картинки в буфере обмена ----
        @JavascriptInterface
        public void setClipImg(final boolean on) { clipImgOn = on; }

        @JavascriptInterface
        public String cimgList() {
            if (secure) return "[]";
            StringBuilder sb = new StringBuilder("[");
            File[] all = cimgFiles();
            for (int n = all.length - 1; n >= 0; n--) {
                String name = all[n].getName();
                String thumb = "";
                try {
                    thumb = new String(readAll(new File(cimgDir(), name.substring(0, name.lastIndexOf('.')) + ".t")), "UTF-8");
                } catch (Exception ignored) { }
                if (sb.length() > 1) sb.append(',');
                sb.append("{\"id\":").append(JSONObject.quote(name))
                  .append(",\"thumb\":").append(JSONObject.quote(thumb)).append('}');
            }
            return sb.append(']').toString();
        }

        @JavascriptInterface
        public void cimgSend(final String id) {
            if (secure || !cimgOk(id)) return;
            try {
                deliverImage(readAll(new File(cimgDir(), id)), id.endsWith(".jpg") ? "image/jpeg" : "image/png", "");
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void cimgDelete(final String id) {
            if (cimgOk(id)) cimgRemove(id);
        }

        @JavascriptInterface
        public void cimgClear() {
            for (File f : cimgFiles()) cimgRemove(f.getName());
        }

        @JavascriptInterface
        public void galDelete(final String id) {
            if (galOk(id)) galRemove(id);
        }

        // ---- Зашифрованное хранилище для быстрых фраз и замен ----
        @JavascriptInterface
        public String dataLoad(final String name) { return dataStore(name) == null ? "" : dataStore(name).read(); }

        @JavascriptInterface
        public boolean dataSave(final String name, final String json) {
            ClipStore s = dataStore(name);
            return s != null && s.write(json);
        }

        // ---- Курсор по пробелу и парные знаки ----
        @JavascriptInterface
        public void moveCursor(final int dir) {
            ui.post(() -> {
                if (secure) return;
                sendDownUpKeyEvents(dir < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT);
            });
        }

        // Вставляет открывающий и закрывающий знак, курсор остаётся между ними. Выделенный текст оборачивается.
        @JavascriptInterface
        public void pair(final String open, final String close) {
            ui.post(() -> {
                if (secure) return;
                InputConnection c = getCurrentInputConnection();
                if (c == null) return;
                c.beginBatchEdit();
                try {
                    CharSequence sel = c.getSelectedText(0);
                    if (sel != null && sel.length() > 0) {
                        c.commitText(open + sel + close, 1);
                    } else {
                        c.commitText(open, 1);
                        c.commitText(close, 0);
                    }
                } finally {
                    c.endBatchEdit();
                }
            });
        }

        @JavascriptInterface
        public void click(final int kind, final int vol) {
            SoundPool pool = sounds;
            if (pool == null) return;
            if (muteSilent) {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am != null && am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL) return;
            }
            float v = Math.max(0.05f, Math.min(1f, vol / 100f));
            pool.play(soundIds[Math.max(0, Math.min(3, kind))], v, v, 1, 0, 1f);
        }

        @JavascriptInterface
        public void setSoundMute(final boolean on) { muteSilent = on; }

        @JavascriptInterface
        public void setSoundSet(final int set) {
            ui.post(() -> {
                int n = Math.max(0, Math.min(SND_LEN.length - 1, set));
                if (n == soundSet && sounds != null) return;
                SoundPool old = sounds;
                sounds = null;
                if (old != null) old.release();
                soundSet = n;
                initSounds();
            });
        }

        @JavascriptInterface
        public void setClipOn(final boolean on) { clipOn = on; }

        @JavascriptInterface
        public void setPassLock(final int minutes) {
            PassStore.lockMinutes = Math.max(0, minutes);
            prefs().edit().putInt("lockmin", PassStore.lockMinutes).apply();
        }

        // История буфера обмена: зашифрованный файл в закрытой папке приложения
        @JavascriptInterface
        public String clipLoad() { return clipStore().read(); }

        @JavascriptInterface
        public boolean clipSave(final String json) { return clipStore().write(json); }

        // Текущий буфер обмена, если там не помеченное как секретное
        @JavascriptInterface
        public String clipCurrent() {
            if (secure) return "";
            String t = currentClipText();
            return t == null ? "" : t;
        }

        // Слово перед курсором: подсказки проверяют, что курсор не уехал
        @JavascriptInterface
        public String wordBefore() {
            if (secure) return "";
            InputConnection c = getCurrentInputConnection();
            if (c == null) return "";
            CharSequence b = c.getTextBeforeCursor(40, 0);
            if (b == null) return "";
            int i = b.length();
            while (i > 0 && Character.isLetter(b.charAt(i - 1))) i--;
            return b.subSequence(i, b.length()).toString();
        }

        @JavascriptInterface
        public void setHeight(final int pct) {
            ui.post(() -> {
                heightPct = pct;
                if (web == null || baseHeight == 0) return;
                web.setLayoutParams(new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, Math.round(baseHeight * pct / 100f)));
            });
        }

        @JavascriptInterface
        public void haptic() {
            ui.post(() -> web.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP,
                    HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING));
        }

        // заменяет len последних символов (UTF-16) на text: так работает символ по зажатию
        @JavascriptInterface
        public void replace(final int len, final String text) {
            ui.post(() -> {
                InputConnection c = getCurrentInputConnection();
                if (c == null) return;
                c.deleteSurroundingText(len, 0);
                c.commitText(text, 1);
            });
        }

        @JavascriptInterface
        public void setOverlay(final boolean on) {
            ui.post(() -> {
                overlay = on;
                if (getWindow() != null && getWindow().getWindow() != null) {
                    getWindow().getWindow().getDecorView().requestLayout();
                }
            });
        }

        @JavascriptInterface
        public void paste() {
            ui.post(() -> {
                ClipboardManager board = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                ClipData clip = board.getPrimaryClip();
                InputConnection c = getCurrentInputConnection();
                if (c == null || clip == null || clip.getItemCount() == 0) return;
                CharSequence text = clip.getItemAt(0).coerceToText(KeyboardService.this);
                c.commitText(text, 1);
            });
        }

        @JavascriptInterface
        public void commit(final String text) {
            ui.post(() -> {
                InputConnection c = getCurrentInputConnection();
                if (c != null) c.commitText(text, 1);
            });
        }

        @JavascriptInterface
        public void backspace() {
            ui.post(() -> sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL));
        }

        @JavascriptInterface
        public void enter() {
            ui.post(() -> {
                maybeOfferSave();
                if (!sendDefaultEditorAction(true)) sendKeyChar('\n');
            });
        }

        @JavascriptInterface
        public void switchKeyboard() {
            ui.post(() -> ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                    .showInputMethodPicker());
        }
    }
}
