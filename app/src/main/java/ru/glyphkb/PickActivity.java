package ru.glyphkb;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * Открывает системный выбор картинки для редактора стикеров. Картинка уменьшается до 2048 px по большей стороне,
 * поворачивается по EXIF и передаётся в клавиатуру. Файл читается один раз и нигде не сохраняется.
 */
public class PickActivity extends Activity {
    private static final int MAX_BYTES = 25 * 1024 * 1024;
    private static final int MAX_SIDE = 2048;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
        pick.setType("image/*");
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(pick, 1);
        } catch (Exception e) {
            Toast.makeText(this, "Не нашлось приложения для выбора картинки", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result == RESULT_OK && data != null && data.getData() != null) {
            try {
                // Читаем сразу, пока у нас есть временное право на чтение выбранного файла
                String url = load(getContentResolver(), data.getData());
                if (url != null) KeyboardService.onPicked(url);
                else Toast.makeText(this, "Не удалось открыть картинку", Toast.LENGTH_SHORT).show();
            } catch (Throwable e) {
                Toast.makeText(this, "Не удалось открыть картинку", Toast.LENGTH_SHORT).show();
            }
        }
        finish();
    }

    static String load(ContentResolver cr, Uri u) throws Exception {
        String type = cr.getType(u);
        byte[] data;
        try (InputStream in = cr.openInputStream(u)) {
            if (in == null) return null;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
                if (buf.size() > MAX_BYTES) return null;
            }
            data = buf.toByteArray();
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / sample > MAX_SIDE) sample *= 2;
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length, d);
        if (b == null) return null;
        b = rotate(b, exifOrientation(data));
        boolean png = type != null && (type.equals("image/png") || type.equals("image/webp") || type.equals("image/gif"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, 90, out);
        b.recycle();
        return "data:" + (png ? "image/png" : "image/jpeg") + ";base64,"
                + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    private static int exifOrientation(byte[] data) {
        try {
            return new ExifInterface(new ByteArrayInputStream(data))
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        } catch (Throwable e) {
            return ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private static Bitmap rotate(Bitmap b, int orientation) {
        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90: m.postRotate(90); break;
            case ExifInterface.ORIENTATION_ROTATE_180: m.postRotate(180); break;
            case ExifInterface.ORIENTATION_ROTATE_270: m.postRotate(270); break;
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.postScale(1, -1); break;
            default: return b;
        }
        try {
            Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            if (r != b) b.recycle();
            return r;
        } catch (Throwable e) {
            return b;
        }
    }
}
