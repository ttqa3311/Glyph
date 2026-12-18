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
import android.media.AudioManager;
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
        offerPassword = null;
        offerLogin = null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        current = this;
    }

    @Override
    public void onStartInput(EditorInfo info, boolean restarting) {
        super.onStartInput(info, restarting);
        currentPackage = info == null || info.packageName == null ? "" : info.packageName;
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
        });
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true); // чтобы настройки сохранялись
        web.setBackgroundColor(Color.TRANSPARENT); // Liquid Glass: за клавишами нет подложки
        if (getWindow() != null && getWindow().getWindow() != null) {
            getWindow().getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }
        web.addJavascriptInterface(new Bridge(), "Android");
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
        js("window.setSecure && setSecure(" + secure + ")");
        if (openPassPending) {
            openPassPending = false;
            js("window.openPass && openPass()");
        }
        refreshCaps();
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
    private boolean acceptsPng(EditorInfo info) {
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
            if (ClipDescription.compareMimeTypes("image/png", t)) return true;
        }
        return false;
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
        if (current == this) current = null;
        destroyVoice();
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
            long left = Math.max(0, (PassStore.unlockedUntil - System.currentTimeMillis()) / 1000);
            int count = secureLock ? store().all().length() : 0;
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
                c.commitText(e.optString("login".equals(what) ? "login" : "password"), 1);
            });
        }

        @JavascriptInterface
        public void passDelete(final String id) {
            if (!PassStore.isUnlocked()) return; // синхронно: список в JS сразу перечитывается
            try {
                store().delete(id);
            } catch (Exception ignored) { }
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
            ui.post(() -> {
                InputConnection c = getCurrentInputConnection();
                EditorInfo info = getCurrentInputEditorInfo();
                if (c == null) return;
                boolean ok = false;
                try {
                    if (Build.VERSION.SDK_INT >= 25 && info != null && acceptsPng(info)) {
                        File dir = new File(getCacheDir(), "stickers");
                        dir.mkdirs();
                        File[] old = dir.listFiles();
                        if (old != null) {
                            for (File f : old) {
                                if (System.currentTimeMillis() - f.lastModified() > 3600000L) f.delete();
                            }
                        }
                        File file = new File(dir, "s" + System.currentTimeMillis() + ".png");
                        try (FileOutputStream out = new FileOutputStream(file)) {
                            out.write(Base64.decode(base64, Base64.DEFAULT));
                        }
                        Uri uri = new Uri.Builder().scheme("content")
                                .authority(StickerProvider.AUTHORITY).appendPath(file.getName()).build();
                        InputContentInfo content = new InputContentInfo(uri,
                                new ClipDescription("sticker", new String[]{"image/png"}));
                        ok = c.commitContent(content,
                                InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null);
                    }
                } catch (Exception ignored) { }
                if (!ok) c.commitText(fallback, 1);
            });
        }

        @JavascriptInterface
        public void click() {
            ui.post(() -> ((AudioManager) getSystemService(AUDIO_SERVICE))
                    .playSoundEffect(AudioManager.FX_KEYPRESS_STANDARD));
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
