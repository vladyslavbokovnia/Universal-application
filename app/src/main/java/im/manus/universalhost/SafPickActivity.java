package im.manus.universalhost;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.ResultReceiver;

/**
 * Прозрачное окно для системного выбора файла или папки (команды телефона модуля Joysticks).
 * Вызывающий передаёт ResultReceiver в extra «reply»; extra «tree» — выбирать папку. Ответ: «uri» или пусто при отмене.
 */
public class SafPickActivity extends Activity {

    private ResultReceiver reply;
    private boolean sent;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        reply = getIntent().getParcelableExtra("reply");
        if (state != null) return;          // окно выбора уже открыто
        boolean tree = getIntent().getBooleanExtra("tree", false);
        Intent i = tree ? new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                : new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try {
            startActivityForResult(i, 1);
        } catch (Throwable t) {
            finish();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        Uri uri = result == RESULT_OK && data != null ? data.getData() : null;
        if (uri != null && getIntent().getBooleanExtra("tree", false)) {
            // доступ к папке сохраняется и после перезагрузки
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        }
        send(uri);
        finish();
    }

    private void send(Uri uri) {
        if (sent || reply == null) return;
        sent = true;
        Bundle b = new Bundle();
        if (uri != null) b.putString("uri", uri.toString());
        reply.send(0, b);
    }

    @Override
    protected void onDestroy() {
        if (isFinishing()) send(null);
        super.onDestroy();
    }
}
