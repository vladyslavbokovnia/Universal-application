package dev.omalauncher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import im.manus.universalhost.Deps

/** Fallback used by the upstream Voice recognizer when a phone exposes only a speak-now activity. */
class SpeakNowActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        val ask = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE)?.let {
            ask.putExtra(RecognizerIntent.EXTRA_LANGUAGE, it)
        }
        try {
            startActivityForResult(ask, REQUEST)
        } catch (_: Throwable) {
            deliver(null)
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST) return
        val heard = if (resultCode == RESULT_OK) {
            data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        } else null
        deliver(heard)
        finish()
    }

    private fun deliver(heard: String?) {
        try {
            val engine = Deps.create(this, "voice", "im.manus.deps.voice.VoiceEngine", Any::class.java)
            engine.javaClass.getMethod("spoken", String::class.java).invoke(engine, heard)
        } catch (_: Throwable) { }
    }

    companion object { private const val REQUEST = 8812 }
}
