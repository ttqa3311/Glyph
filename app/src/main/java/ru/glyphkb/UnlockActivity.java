package ru.glyphkb;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Bundle;
import android.widget.Toast;

/** Просит подтвердить блокировку экрана (PIN, рисунок, отпечаток) перед доступом к Glyph Pass. */
public class UnlockActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        Intent confirm = (km != null && km.isDeviceSecure())
                ? km.createConfirmDeviceCredentialIntent("Glyph Pass", "Подтвердите, что это вы")
                : null;
        if (confirm == null) {
            Toast.makeText(this, "Включите блокировку экрана, чтобы пользоваться Glyph Pass",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        startActivityForResult(confirm, 1);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result == RESULT_OK) {
            PassStore.unlock();
            KeyboardService.onUnlocked();
        }
        finish();
    }
}
