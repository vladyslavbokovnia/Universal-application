package dev.omalauncher

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast

/** Small host-owned picker so the dynamically loaded Voice module can receive an image URI. */
class VoiceAttachmentActivity : Activity() {
    companion object {
        private const val PICK_IMAGE = 4107
        @Volatile private var voiceEngine: Any? = null
        @JvmStatic fun setEngine(engine: Any?) { voiceEngine = engine }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivityForResult(pick, PICK_IMAGE)
        } catch (error: Throwable) {
            Toast.makeText(this, "Не удалось открыть выбор изображения", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    @Deprecated("Deprecated in Android API; retained for Android 11 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_IMAGE) {
            finish()
            return
        }
        val uri: Uri? = if (resultCode == RESULT_OK) data?.data else null
        if (uri != null) {
            try {
                val engine = voiceEngine ?: throw IllegalStateException("Voice engine не подключён")
                voiceEngine = null
                engine.javaClass.getMethod("attachImage", Uri::class.java).invoke(engine, uri)
                Toast.makeText(this, "Изображение добавлено к следующему сообщению", Toast.LENGTH_SHORT).show()
            } catch (error: Throwable) {
                Toast.makeText(this, "Не удалось передать изображение в Voice", Toast.LENGTH_LONG).show()
            }
        }
        finish()
    }
}
