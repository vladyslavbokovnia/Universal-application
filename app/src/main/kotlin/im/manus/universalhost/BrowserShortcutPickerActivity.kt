package im.manus.universalhost

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Выбор команды браузера для приложений, которые создают ярлыки старым способом CREATE_SHORTCUT
 * (список «App shortcut» в Micro Gesture и подобных). Показывает папки закладок («следующая закладка
 * папки по кругу») и список команд. Команда возвращается ярлыком universal://browser/<команда>,
 * папка: ярлыком, который открывает окно браузера с extra bmcycle (id папки).
 * Список нарисован самим окном с тёмным фоном, а не системным диалогом: на части телефонов у диалога белый текст на белом.
 */
class BrowserShortcutPickerActivity : Activity() {

    private class Folder(val id: Long, val title: String, val picture: File?)

    private val commands = arrayOf(
        "next_tab" to "Следующая вкладка",
        "prev_tab" to "Предыдущая вкладка",
        "tabs" to "Панель вкладок",
        "new_tab" to "Новая вкладка",
        "close_tab" to "Закрыть вкладку",
        "back" to "Назад",
        "reload" to "Обновить страницу",
        "scroll_down" to "Страница вниз",
        "scroll_up" to "Страница вверх",
        "scroll_top" to "В начало страницы",
        "scroll_bottom" to "В конец страницы",
        "hub" to "Показать или скрыть кнопку",
        "fullscreen" to "Полный экран",
        "close_layer" to "Закрыть панель или меню",
        "open_browser" to "Открыть браузер"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val d = resources.displayMetrics.density
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun header(text: String) = TextView(this).apply {
            this.text = text
            setTextColor(0xFFB0B0B0.toInt())
            textSize = 14f
            setPadding((18 * d).toInt(), (14 * d).toInt(), (18 * d).toInt(), (6 * d).toInt())
        }

        fun item(text: String, onClick: () -> Unit) = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding((18 * d).toInt(), (14 * d).toInt(), (18 * d).toInt(), (14 * d).toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        val folders = loadFolders()
        if (folders.isNotEmpty()) {
            list.addView(header("Папка закладок: следующая закладка по кругу"))
            for (f in folders) list.addView(item("📁 " + f.title) { deliverFolder(f) })
        }
        list.addView(header("Команда браузера"))
        for ((cmd, label) in commands) list.addView(item(label) { deliver(cmd, label) })

        val scroll = ScrollView(this).apply {
            addView(list, FrameLayout.LayoutParams(-1, -2))
            background = GradientDrawable().apply {
                setColor(0xFF1E1E1E.toInt())
                cornerRadius = 14 * d
                setStroke((1 * d).toInt().coerceAtLeast(1), 0xFF555555.toInt())
            }
        }
        val root = FrameLayout(this)
        val lp = FrameLayout.LayoutParams(-1, -2, Gravity.CENTER)
        val m = (24 * d).toInt()
        lp.setMargins(m, m, m, m)
        root.addView(scroll, lp)
        root.setOnClickListener { finish() }
        scroll.setOnClickListener { }
        setContentView(root)
    }

    /** Папки закладок браузера: id, название и картинка (своя, а если нет, значок первой закладки внутри). */
    private fun loadFolders(): List<Folder> {
        val out = ArrayList<Folder>()
        try {
            // файл настроек модуля «Браузер» (то же имя, что PREFS в Browser.java)
            val raw = getSharedPreferences("module________", MODE_PRIVATE).getString("bookmarks", null) ?: return out
            val arr: JSONArray = (if (raw.trim().startsWith("{")) JSONObject(raw).optJSONArray("items") else JSONArray(raw))
                ?: return out
            val items = ArrayList<JSONObject>()
            for (i in 0 until arr.length()) items.add(arr.getJSONObject(i))
            val dir = File(filesDir, "ubthumbs")
            for (o in items) {
                if (o.optInt("f", 0) != 1) continue
                val id = o.optLong("i")
                var pic: File? = File(dir, "bm_$id.png").takeIf { it.exists() }
                if (pic == null) {
                    val first = items.firstOrNull { it.optLong("par", 0) == id && it.optInt("f", 0) != 1 }
                    if (first != null) pic = File(dir, "bm_" + first.optLong("i") + ".png").takeIf { it.exists() }
                }
                out.add(Folder(id, o.optString("t", "").ifBlank { "Папка" }, pic))
            }
        } catch (t: Throwable) { }
        return out
    }

    private fun deliverFolder(f: Folder) {
        // тот же запуск, что у закреплённого ярлыка папки в браузере: окно браузера и extra bmcycle
        val launch = Intent(Intent.ACTION_VIEW)
            .setClassName(packageName, "im.manus.universalhost.BrowserApp")
            .putExtra("bmcycle", f.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val result = Intent()
            .putExtra(Intent.EXTRA_SHORTCUT_INTENT, launch)
            .putExtra(Intent.EXTRA_SHORTCUT_NAME, f.title)
        val bmp: Bitmap? = try {
            f.picture?.let { BitmapFactory.decodeFile(it.path) }?.let { Bitmap.createScaledBitmap(it, 192, 192, true) }
        } catch (t: Throwable) { null }
        if (bmp != null) {
            result.putExtra(Intent.EXTRA_SHORTCUT_ICON, bmp)
        } else {
            result.putExtra(
                Intent.EXTRA_SHORTCUT_ICON_RESOURCE,
                Intent.ShortcutIconResource.fromContext(this, R.drawable.ic_browser_app)
            )
        }
        setResult(RESULT_OK, result)
        finish()
    }

    private fun deliver(cmd: String, label: String) {
        val launch = Intent(Intent.ACTION_VIEW, Uri.parse("universal://browser/$cmd"))
            .setClassName(packageName, "im.manus.universalhost.BrowserCommandActivity")
        val result = Intent()
            .putExtra(Intent.EXTRA_SHORTCUT_INTENT, launch)
            .putExtra(Intent.EXTRA_SHORTCUT_NAME, "Браузер: $label")
            .putExtra(
                Intent.EXTRA_SHORTCUT_ICON_RESOURCE,
                Intent.ShortcutIconResource.fromContext(this, R.drawable.ic_browser_app)
            )
        setResult(RESULT_OK, result)
        finish()
    }
}
