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
import android.content.res.ColorStateList
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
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
    private lateinit var mine: LinearLayout
    private var catalog: List<Pair<String, String>> = emptyList()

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

        mine = LinearLayout(this)
        mine.orientation = LinearLayout.VERTICAL
        mine.setPadding(0, dp(16), 0, 0)
        box.addView(mine)

        list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        list.setPadding(0, dp(16), 0, 0)
        box.addView(list)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.BLACK)
        scroll.addView(box)
        setContentView(scroll)
        showInstalled()
        loadCatalog()
    }

    /** Установленные скрипты: напротив каждого выключатель и удаление (по второму нажатию). */
    private fun showInstalled() {
        mine.removeAllViews()
        val scripts = ScriptUpdater.installed()
        mine.addView(label(if (scripts.isEmpty()) "Установленных скриптов нет" else "Установленные"))
        for (s in scripts) mine.addView(scriptRow(s))
    }

    private fun scriptRow(s: ScriptUpdater.Installed): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(0, dp(6), 0, dp(6))

        val name = label(s.name)
        name.alpha = if (s.enabled) 1f else 0.5f
        row.addView(name, LinearLayout.LayoutParams(0, -2, 1f))

        val sw = Switch(this)
        sw.isChecked = s.enabled
        sw.contentDescription = "Включить скрипт " + s.name
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        sw.thumbTintList = ColorStateList(states, intArrayOf(Color.WHITE, Color.GRAY))
        sw.trackTintList = ColorStateList(states, intArrayOf(Color.LTGRAY, Color.DKGRAY))
        sw.setPadding(dp(8), dp(8), dp(8), dp(8))
        sw.setOnCheckedChangeListener { _, on -> change { ScriptUpdater.setEnabled(s.file, on) } }
        row.addView(sw)

        var armed = false
        lateinit var del: TextView
        del = button("🗑") {
            if (armed) {
                change { ScriptUpdater.delete(s.file) }
            } else {
                armed = true
                del.text = "Удалить?"
                del.postDelayed({ armed = false; del.text = "🗑" }, 3000)
            }
        }
        del.contentDescription = "Удалить скрипт " + s.name
        row.addView(del, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        return row
    }

    private fun change(action: () -> Unit) {
        try {
            action()
        } catch (t: Throwable) {
            toast("Не получилось: " + (t.message ?: t.javaClass.simpleName))
        }
        refresh()
    }

    /** Перерисовать оба списка; делается после кадра, чтобы не удалять кнопку из её же обработчика. */
    private fun refresh() {
        mine.post {
            showInstalled()
            if (catalog.isNotEmpty()) showCatalog(catalog, null)
        }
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
        catalog = items
        list.removeAllViews()
        if (items.isEmpty()) {
            list.addView(label("Список openscript не загрузился" + (error?.let { ": $it" } ?: "")))
            list.addView(button("↻ Повторить") { loadCatalog() })
            return
        }
        list.addView(label("openscript"))
        for ((name, url) in items) {
            val mark = if (ScriptUpdater.isInstalled(url)) "✓ " else "⬇ "
            list.addView(button(mark + name) { install { ScriptUpdater.installUrl(url) } })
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
            runOnUiThread {
                toast(message)
                if (!isDestroyed) refresh()
            }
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
