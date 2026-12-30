package im.manus.universalhost

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Установка новых скриптов браузера: по ссылке, из файла или из репозитория openscript. */
class ScriptInstallActivity : Activity() {

    companion object {
        private const val REQ_FILE = 1
        private const val CATALOG = "https://raw.githubusercontent.com/vladyslavbokovnia/openscript/main/README.md"
    }

    private lateinit var input: EditText
    private lateinit var list: LinearLayout

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(16), dp(16), dp(16), dp(32))

        input = EditText(this)
        input.hint = "Ссылка на .user.js"
        input.setSingleLine()
        input.setTextColor(Color.WHITE)
        input.setHintTextColor(Color.GRAY)
        box.addView(input, LinearLayout.LayoutParams(-1, -2))

        box.addView(button("📋 Вставить из буфера") { paste() })
        box.addView(button("⬇ Установить по ссылке") {
            val url = input.text.toString().trim()
            if (url.isNotEmpty()) install { ScriptUpdater.installUrl(url) }
        })
        box.addView(button("📄 Установить из файла") { pickFile() })

        list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        list.setPadding(0, dp(16), 0, 0)
        box.addView(list)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.BLACK)
        scroll.addView(box)
        setContentView(scroll)
        loadCatalog()
    }

    private fun label(s: String): TextView {
        val t = TextView(this)
        t.text = s
        t.textSize = 18f
        t.setTextColor(Color.WHITE)
        return t
    }

    private fun button(s: String, onClick: () -> Unit): TextView {
        val b = label(s)
        b.gravity = Gravity.CENTER
        b.setPadding(dp(12), dp(14), dp(12), dp(14))
        val bg = GradientDrawable()
        bg.setColor(Color.rgb(26, 26, 26))
        bg.setStroke(dp(1), Color.WHITE)
        bg.cornerRadius = dp(8).toFloat()
        b.background = bg
        b.setOnClickListener { onClick() }
        b.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
        return b
    }

    private fun toast(s: String) = HostToast.show(applicationContext, s, Toast.LENGTH_LONG)

    private fun paste() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val s = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (s.isNullOrEmpty()) toast("Буфер пуст") else input.setText(s)
    }

    /** Список скриптов берётся из ссылок в README репозитория openscript. */
    private fun loadCatalog() {
        list.removeAllViews()
        list.addView(label("Загружаю список openscript…"))
        Thread {
            var error: String? = null
            var items: List<Pair<String, String>> = emptyList()
            try {
                val text = ScriptUpdater.download(CATALOG)
                items = Regex("\\[([^\\]]+)]\\((https://[^)\\s]+\\.user\\.js)\\)").findAll(text)
                    .map { it.groupValues[1] to it.groupValues[2] }
                    .distinctBy { it.second }
                    .toList()
            } catch (t: Throwable) {
                error = t.message ?: t.javaClass.simpleName
            }
            runOnUiThread { if (!isDestroyed) showCatalog(items, error) }
        }.start()
    }

    private fun showCatalog(items: List<Pair<String, String>>, error: String?) {
        list.removeAllViews()
        if (items.isEmpty()) {
            list.addView(label("Список openscript не загрузился" + (error?.let { ": $it" } ?: "")))
            list.addView(button("↻ Повторить") { loadCatalog() })
            return
        }
        list.addView(label("openscript"))
        for ((name, url) in items) {
            val mark = if (ScriptUpdater.isInstalled(url)) "✓ " else "⬇ "
            list.addView(button(mark + name) {
                install {
                    val result = ScriptUpdater.installUrl(url)
                    runOnUiThread { if (!isDestroyed) showCatalog(items, null) }
                    result
                }
            })
        }
    }

    /** [job] выполняется в фоне и возвращает сообщение для пользователя. */
    private fun install(job: () -> String) {
        toast("Устанавливаю…")
        Thread {
            val message = try {
                job()
            } catch (t: Throwable) {
                "Не установлено: " + (t.message ?: t.javaClass.simpleName)
            }
            runOnUiThread { toast(message) }
        }.start()
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_FILE)
        } catch (t: Throwable) {
            toast("Не найдено приложение для выбора файла")
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_FILE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        install { ScriptUpdater.installText(displayName(uri), readText(uri)) }
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return it }
        }
        return uri.lastPathSegment ?: "script"
    }

    private fun readText(uri: Uri): String {
        val src = contentResolver.openInputStream(uri) ?: throw IOException("файл не открылся")
        return src.use {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16384)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > 2 * 1024 * 1024) throw IOException("файл больше 2 МБ")
            }
            String(out.toByteArray(), Charsets.UTF_8)
        }
    }
}
