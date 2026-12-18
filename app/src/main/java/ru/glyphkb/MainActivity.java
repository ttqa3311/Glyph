package ru.glyphkb;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Приложение-активатор: три шага включения клавиатуры и проверка. */
public class MainActivity extends Activity {
    private TextView stepEnable, stepPick, stepMic, stepLock;

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView text(LinearLayout box, String s, int sp, boolean bold, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(14), 0, dp(4));
        box.addView(t);
        return t;
    }

    private Button button(LinearLayout box, String s, Runnable action) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(v -> action.run());
        box.addView(b);
        return b;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(32), dp(24), dp(32));
        scroll.addView(box);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        icon.setPadding(0, 0, 0, dp(8));
        box.addView(icon, new LinearLayout.LayoutParams(dp(96), dp(96)));
        text(box, "Клавиатура Glyph", 26, true, Color.DKGRAY);
        text(box, "Шрифты, символы, эмодзи, перевод, голосовой ввод и Glyph Pass. Чтобы начать, пройдите шаги ниже.",
                15, false, Color.GRAY);

        stepEnable = text(box, "", 17, true, Color.DKGRAY);
        button(box, "Открыть настройки клавиатур", () ->
                startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)));

        stepPick = text(box, "", 17, true, Color.DKGRAY);
        button(box, "Выбрать клавиатуру", () ->
                ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showInputMethodPicker());

        stepMic = text(box, "", 17, true, Color.DKGRAY);
        button(box, "Разрешить микрофон", this::requestMic);
        text(box, "Нужен только для голосового ввода. Речь распознаёт системная служба.", 13, false, Color.GRAY);

        stepLock = text(box, "", 17, true, Color.DKGRAY);
        text(box, "Glyph Pass хранит пароли в зашифрованном виде и открывает их только после подтверждения блокировки экрана.",
                13, false, Color.GRAY);

        text(box, "Проверка", 17, true, Color.DKGRAY);
        EditText test = new EditText(this);
        test.setHint("Нажмите сюда и печатайте");
        box.addView(test);

        text(box, "Android предупредит, что клавиатура видит вводимый текст. Это стандартное сообщение для любой "
                + "сторонней клавиатуры. Интернет используется только переводчиком, если вы его включили.",
                12, false, Color.GRAY);
        setContentView(scroll);
        if (getIntent().getBooleanExtra("mic", false)) requestMic();
    }

    private void requestMic() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        refresh();
    }

    private void mark(TextView t, boolean ok, String title) {
        t.setText((ok ? "✓  " : "○  ") + title);
        t.setTextColor(ok ? Color.parseColor("#2E9E5B") : Color.DKGRAY);
    }

    private void refresh() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        boolean enabled = false;
        for (InputMethodInfo info : imm.getEnabledInputMethodList()) {
            if (getPackageName().equals(info.getPackageName())) enabled = true;
        }
        String current = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        boolean picked = current != null && current.startsWith(getPackageName() + "/");
        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        boolean lock = km != null && km.isDeviceSecure();
        mark(stepEnable, enabled, "1. Включить клавиатуру");
        mark(stepPick, picked, "2. Выбрать клавиатуру");
        mark(stepMic, mic, "3. Микрофон (по желанию)");
        mark(stepLock, lock, lock ? "Блокировка экрана включена" : "Для Glyph Pass включите блокировку экрана");
    }
}
