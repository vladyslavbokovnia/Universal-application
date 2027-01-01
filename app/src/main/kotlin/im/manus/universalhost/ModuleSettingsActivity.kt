package im.manus.universalhost

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/**
 * Экран настроек модуля (или папки). Здесь единственное место, где у модулей есть текст:
 * на экране модулей остаются только значки.
 *
 * Управление настройками: нажатие на логотип озвучивает настройку; долгое нажатие переключает
 * (для включателей; отдельного переключателя на экране нет, выключенное тускнеет), а у ползунка открывает
 * панель с ним внизу экрана; долгое нажатие и движение пальцем перетаскивает настройку на новое место,
 * порядок запоминается для модуля. Выбор, список приложений и ввод текста тоже панели внутри окна, не диалоги.
 */
class ModuleSettingsActivity : Activity() {

    companion object {
        const val EXTRA_TARGET = "target"       // имя модуля либо ModuleStorage.folderTarget(...)
        const val EXTRA_FOLDER = "folder"       // id папки, если открыты настройки папки
        private const val REQ_IMAGE = 1
        private const val REQ_TREE = 2
        private const val ORDER_KEY = "_host_order"   // порядок настроек: id через перевод строки
        private const val TAG_LOGO = "logo"
        private const val OFF_ALPHA = 0.5f      // выключенное: заметно на чёрном экране, но тусклее включённого
    }

    private lateinit var target: String
    private var folderId: String? = null
    private var pendingKey: String? = null
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private lateinit var root: FrameLayout      // экран настроек + панели поверх него (вместо системных диалогов)
    private var panel: View? = null

    // живые мониторы (SettingItem.MONITOR)
    private class MonitorRow(val key: String, val value: TextView, val status: TextView, val graph: MonitorView)
    private val monitors = ArrayList<MonitorRow>()
    private var monitorPlugin: IPlugin? = null
    private val ui = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refreshMonitors()
            if (monitors.isNotEmpty()) ui.postDelayed(this, 500)
        }
    }

    // строки настроек, которые можно переставлять
    private class Entry(val id: String, val view: View)
    private val entries = ArrayList<Entry>()
    private var currentIds = ArrayList<String>()
    private val says = HashMap<View, () -> String>()        // что озвучить по нажатию
    private val toggles = HashMap<View, () -> Unit>()       // что делает долгое нажатие

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val t = intent.getStringExtra(EXTRA_TARGET)
        if (t == null) {
            finish()
            return
        }
        target = t
        title = t // карточка в недавних подписана именем модуля (PWA-стиль)
        applyModuleTaskDescription(t)
        folderId = intent.getStringExtra(EXTRA_FOLDER)
        pendingKey = savedInstanceState?.getString("pending")

        scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.BLACK)
        scroll.clipChildren = false
        content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.clipChildren = false
        content.clipToPadding = false
        content.setPadding(dp(16), dp(16), dp(16), dp(32))
        scroll.addView(content)
        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(scroll, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        build()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pending", pendingKey)
    }

    override fun onBackPressed() {
        if (panel != null) closePanel() else super.onBackPressed()
    }

    /** Карточка в недавних со значком самого модуля, а не хоста; окно из ярлыка (module://) попадает в модуль «Недавние». */
    @Suppress("DEPRECATION")
    private fun applyModuleTaskDescription(name: String) {
        if (intent.getStringExtra(EXTRA_FOLDER) != null) return
        try {
            setTaskDescription(android.app.ActivityManager.TaskDescription(name, ModuleWindows.icon(this, name, 192), Color.BLACK))
        } catch (t: Throwable) { }
    }

    // ------------------------------------------------------------ сборка экрана

    private fun build() {
        ui.removeCallbacks(tick)
        monitors.clear()
        entries.clear()
        says.clear()
        toggles.clear()
        currentIds = ArrayList()
        content.removeAllViews()
        gridRow = null
        val fid = folderId
        if (fid != null) buildFolder(fid) else buildModule()
        if (monitors.isNotEmpty()) ui.post(tick)
    }

    override fun onResume() {
        super.onResume()
        if (intent.data?.scheme == "module" && intent.getStringExtra(EXTRA_FOLDER) == null) {
            ModuleWindows.record(this, target, Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        // окно модуля из ярлыка или «Недавних»: карточку хоста в системных «Недавних» прячем
        if (intent.data?.scheme == "module") HostRecents.hideHostCard(this)
        CoreAccessibilityService.instance?.refreshIfStale()
        ui.removeCallbacks(tick)
        if (monitors.isNotEmpty()) ui.post(tick)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(tick)
    }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
        tts?.shutdown()
        tts = null
        super.onDestroy()
    }

    private fun refreshMonitors() {
        val p = monitorPlugin ?: return
        for (m in monitors) {
            val raw = try { p.execute(mapOf("command" to "monitor:" + m.key)) } catch (t: Throwable) { null }
            val r = raw as? Map<*, *> ?: continue
            (r["values"] as? IntArray)?.let { m.graph.setSamples(it) }
            (r["value"] as? String)?.let { m.value.text = it }
            (r["status"] as? String)?.let { m.status.text = it }
        }
    }

    private fun monitorRow(item: SettingItem): View {
        val c = card()
        c.addView(labels(item.title, item.summary))
        val value = text("— dBm", 32f, Color.WHITE, true)
        value.gravity = Gravity.CENTER
        value.setPadding(0, dp(8), 0, 0)
        c.addView(value, LinearLayout.LayoutParams(-1, -2))
        val status = text("", 13f, Color.LTGRAY, false)
        status.gravity = Gravity.CENTER
        c.addView(status, LinearLayout.LayoutParams(-1, -2))
        val graph = MonitorView(this)
        c.addView(graph, LinearLayout.LayoutParams(-1, dp(180)).apply { topMargin = dp(8) })
        monitors.add(MonitorRow(item.key, value, status, graph))
        return c
    }

    private fun buildModule() {
        val plugin = PluginRegistry.find(this, target)
        monitorPlugin = plugin
        val prefs = ModuleStorage.prefs(this, target)
        header(IconFactory.forModule(this, plugin, target, 192, false), target,
            plugin?.let { "v" + it.version + "  " + it.description } ?: "Модуль не найден")

        // включатель модуля: тот же логотип без переключателя; место в списке не меняется
        val enabled = switchTile("⏻ Модуль включён", "Выключенный модуль не запускается",
            ModuleStorage.isEnabled(this, target), 72, true) { on ->
            ModuleStorage.setEnabled(this, target, on)
            CoreAccessibilityService.instance?.refreshPlugins()
        }
        addCompact(enabled, 4)
        attachStd(enabled, null, { says[enabled]?.invoke() ?: "" }, toggles[enabled])

        val schema = try {
            (plugin as? ISettingsProvider)?.getSettingsSchema() ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }
        if (schema.isEmpty()) {
            flushGrid()
            content.addView(hint("У этого модуля нет своих настроек"))
            return
        }
        val sorted = sortSchema(schema, prefs)
        currentIds = ArrayList(sorted.map { idOf(it) })
        for (item in sorted) addItem(item, prefs)
        flushGrid()
    }

    private fun buildFolder(id: String) {
        val layout = ModuleStorage.loadLayout(this)
        val node = layout.folder(id)
        if (node == null) {
            finish()
            return
        }
        val custom = ModuleStorage.imagePath(this, target, ModuleStorage.KEY_ICON)
        val icon = custom?.let { ModuleStorage.loadBitmap(it, 192) } ?: IconFactory.monogram(node.name.ifEmpty { "Папка" }, 192, false)
        header(icon, node.name.ifEmpty { "Папка" }, "Модулей в папке: " + node.items.size)

        val rename = actionTile("✏️ Название папки", "", node.name.ifEmpty { "не задано" }) {
            askText("Название папки", node.name) { value ->
                val l = ModuleStorage.loadLayout(this)
                l.rename(id, value)
                ModuleStorage.saveLayout(this, l)
                build()
            }
        }
        val dissolve = actionTile("📤 Расформировать папку", "Модули вернутся на главный экран", "") {
            val l = ModuleStorage.loadLayout(this)
            l.dissolve(id)
            ModuleStorage.saveLayout(this, l)
            finish()
        }
        for (t in listOf(rename, dissolve)) {
            addCompact(t, 4)
            attachStd(t, null, { says[t]?.invoke() ?: "" }, toggles[t])
        }
        flushGrid()
    }

    private fun header(icon: Bitmap, title: String, subtitle: String) {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        val iv = ImageView(this)
        iv.setImageBitmap(icon)
        iv.setOnClickListener { speak("$title. $subtitle") }
        row.addView(iv, LinearLayout.LayoutParams(dp(96), dp(96)))
        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        row.addView(smallBtn("🖼") { pickImage(ModuleStorage.KEY_ICON) })
        row.addView(smallBtn("↺") {
            ModuleStorage.clearImage(this, target, ModuleStorage.KEY_ICON)
            build()
        })
        content.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
    }

    // ------------------------------------------------------------ порядок настроек

    private fun idOf(item: SettingItem): String = if (item.key.isEmpty()) "sec:" + item.title else item.key

    /** Применяет сохранённый порядок; новые настройки встают после своей предыдущей соседки по схеме модуля. */
    private fun sortSchema(schema: List<SettingItem>, prefs: SharedPreferences): List<SettingItem> {
        val saved = (prefs.getString(ORDER_KEY, "") ?: "").split('\n').filter { it.isNotEmpty() }
        if (saved.isEmpty()) return schema
        val pos = HashMap<String, Int>()
        saved.forEachIndexed { i, s -> if (!pos.containsKey(s)) pos[s] = i }
        val result = ArrayList<SettingItem>(schema.filter { pos.containsKey(idOf(it)) }.sortedBy { pos[idOf(it)] ?: 0 })
        for ((i, item) in schema.withIndex()) {
            if (pos.containsKey(idOf(item))) continue
            var at = 0
            var j = i - 1
            while (j >= 0) {
                val k = result.indexOf(schema[j])
                if (k >= 0) {
                    at = k + 1
                    break
                }
                j--
            }
            result.add(at, item)
        }
        return result
    }

    private fun moveItem(id: String, targetId: String) {
        val ids = ArrayList(currentIds)
        val from = ids.indexOf(id)
        val to = ids.indexOf(targetId)
        if (from < 0 || to < 0 || from == to) return
        ids.removeAt(from)
        val t = ids.indexOf(targetId)
        ids.add(if (from < to) t + 1 else t, id)
        ModuleStorage.prefs(this, target).edit().putString(ORDER_KEY, ids.joinToString("\n")).apply()
        ui.post { build() }
    }

    private fun findTarget(x: Float, y: Float, selfId: String?): Entry? {
        var best: Entry? = null
        var bestD = dp(40).toFloat()
        val loc = IntArray(2)
        for (e in entries) {
            if (e.id == selfId) continue
            e.view.getLocationOnScreen(loc)
            val l = loc[0].toFloat()
            val t = loc[1].toFloat()
            val r = l + e.view.width
            val b = t + e.view.height
            val dx = maxOf(l - x, 0f, x - r)
            val dy = maxOf(t - y, 0f, y - b)
            val d = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (d < bestD) {
                bestD = d
                best = e
            }
        }
        return best
    }

    // ------------------------------------------------------------ жесты: тап, долгое нажатие, перетаскивание

    /**
     * Одиночный тап — [onTap] (открыть), двойной — [onDouble] (озвучить). Долгое нажатие без движения (срабатывает при
     * отпускании) — [onLong], например переключить.
     * Долгое нажатие и движение пальцем — перетащить строку на место другой (если [id] задан).
     */
    private inner class Gesture(
        val row: View,
        val id: String?,
        val onTap: () -> Unit,
        val onLong: (() -> Unit)?,
        val onDouble: (() -> Unit)? = null
    ) : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var startScroll = 0
        private var grabbed = false
        private var dragging = false
        private var hover: Entry? = null
        private val slop = ViewConfiguration.get(this@ModuleSettingsActivity).scaledTouchSlop
        private var lastTapAt = 0L
        private val pendingTap = Runnable { onTap() }

        private val grab = Runnable {
            grabbed = true
            row.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            row.parent?.requestDisallowInterceptTouchEvent(true)
        }

        private val autoScroll = object : Runnable {
            override fun run() {
                if (!dragging) return
                val loc = IntArray(2)
                scroll.getLocationOnScreen(loc)
                val dy = when {
                    lastY < loc[1] + dp(90) -> -dp(10)
                    lastY > loc[1] + scroll.height - dp(90) -> dp(10)
                    else -> 0
                }
                if (dy != 0) {
                    scroll.scrollBy(0, dy)
                    follow()
                }
                ui.postDelayed(this, 16)
            }
        }

        private fun moved(): Boolean =
            Math.hypot((lastX - downX).toDouble(), (lastY - downY).toDouble()) > slop

        private fun follow() {
            row.translationX = lastX - downX
            row.translationY = lastY - downY + (scroll.scrollY - startScroll)
            val t = findTarget(lastX, lastY, id)
            if (t?.view !== hover?.view) {
                hover?.view?.let { it.scaleX = 1f; it.scaleY = 1f }
                hover = t
                hover?.view?.let { it.scaleX = 1.12f; it.scaleY = 1.12f }
            }
        }

        private fun finishDrag(drop: Boolean) {
            row.scaleX = 1f
            row.scaleY = 1f
            row.translationX = 0f
            row.translationY = 0f
            row.translationZ = 0f
            hover?.view?.let { it.scaleX = 1f; it.scaleY = 1f }
            val t = hover
            hover = null
            dragging = false
            val me = id
            if (drop && t != null && me != null) moveItem(me, t.id)
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    lastX = downX
                    lastY = downY
                    grabbed = false
                    dragging = false
                    startScroll = scroll.scrollY
                    ui.postDelayed(grab, ViewConfiguration.getLongPressTimeout().toLong())
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    lastX = e.rawX
                    lastY = e.rawY
                    if (!grabbed) {
                        // палец ушёл до долгого нажатия: это прокрутка списка, ScrollView заберёт жест сам
                        if (moved()) ui.removeCallbacks(grab)
                        return true
                    }
                    if (!dragging && id != null && moved()) {
                        dragging = true
                        row.scaleX = 1.15f
                        row.scaleY = 1.15f
                        row.translationZ = dp(8).toFloat()
                        ui.post(autoScroll)
                    }
                    if (dragging) follow()
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    ui.removeCallbacks(grab)
                    ui.removeCallbacks(autoScroll)
                    when {
                        dragging -> finishDrag(true)
                        grabbed -> onLong?.invoke()
                        else -> {
                            val gap = ViewConfiguration.getDoubleTapTimeout().toLong()
                            val now = android.os.SystemClock.uptimeMillis()
                            if (onDouble == null) {
                                onTap()
                            } else if (now - lastTapAt <= gap) {
                                lastTapAt = 0
                                ui.removeCallbacks(pendingTap)
                                onDouble.invoke()
                            } else {
                                lastTapAt = now
                                ui.postDelayed(pendingTap, gap)
                            }
                        }
                    }
                    grabbed = false
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    ui.removeCallbacks(grab)
                    ui.removeCallbacks(autoScroll)
                    if (dragging) finishDrag(false)
                    grabbed = false
                    return true
                }
            }
            return false
        }
    }

    /** Вешает жесты на строку и на её логотип (логотип сам перехватывает касания). */
    private fun attach(v: View, id: String?, tap: () -> Unit, long: (() -> Unit)?, double: (() -> Unit)? = null) {
        val g = Gesture(v, id, tap, long, double)
        v.setOnTouchListener(g)
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c.tag == TAG_LOGO) c.setOnTouchListener(g)
            }
        }
    }

    /**
     * Жесты настроек: двойное нажатие озвучивает, одиночное открывает окно модуля (если оно есть, иначе озвучивает),
     * долгое активирует.
     */
    private fun attachStd(v: View, id: String?, say: () -> String, long: (() -> Unit)?) {
        attach(v, id, { openOrSpeak(say) }, long, { speak(say()) })
    }

    private fun openOrSpeak(say: () -> String) {
        val p = try { PluginRegistry.find(this, target) } catch (e: Throwable) { null }
        if (p is IMainViewProvider) {
            try {
                startActivity(ModuleViewActivity.intentFor(this, target))
                return
            } catch (e: Throwable) { }
        }
        speak(say())
    }

    /** Ставит строку на экран ([per] > 0 — в сетку по [per] в ряд, иначе на всю ширину) и включает жесты. */
    private fun place(item: SettingItem, v: View, per: Int) {
        if (per > 0) {
            addCompact(v, per)
        } else {
            flushGrid()
            content.addView(v)
        }
        val id = idOf(item)
        entries.add(Entry(id, v))
        if (item.type == SettingItem.CUSTOM || item.type == SettingItem.MONITOR) return
        attachStd(v, id, { says[v]?.invoke() ?: plain(item.title) }, toggles[v])
    }

    // ------------------------------------------------------------ логотипы и озвучка
    // Экран настроек без текста: у каждой настройки логотип (крупный, без рамки) и элемент управления.
    // Текст настройки озвучивается по нажатию. Логотип берётся из эмодзи в начале заголовка, иначе это монограмма.

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private fun speak(text: String) {
        val s = text.trim()
        if (s.isEmpty()) return
        val t = tts
        if (t == null) {
            tts = TextToSpeech(applicationContext) { st ->
                if (st == TextToSpeech.SUCCESS) {
                    tts?.language = Locale("ru", "RU")
                    ttsReady = true
                    tts?.speak(s, TextToSpeech.QUEUE_FLUSH, null, "setting")
                }
            }
        } else if (ttsReady) {
            t.speak(s, TextToSpeech.QUEUE_FLUSH, null, "setting")
        }
    }

    /** Эмодзи в начале заголовка («🎧 Дорожка» даёт «🎧»); null, если заголовок начинается с буквы или цифры. */
    private fun logoOf(title: String): String? {
        val first = title.trimStart().substringBefore(' ')
        if (first.isEmpty()) return null
        val cp = first.codePointAt(0)
        return if (cp >= 0x2190 && !Character.isLetterOrDigit(cp)) first else null
    }

    private fun plain(title: String): String {
        val t = title.trim()
        val logo = logoOf(t) ?: return t
        return t.removePrefix(logo).trim()
    }

    /**
     * Делит эмодзи-логотип на символы: «🎧✕» даёт [🎧, ✕]. Вариационные селекторы, модификаторы цвета кожи, знак
     * keycap и склейка через ZWJ остаются в своём символе, флаги (пары региональных индикаторов) тоже.
     */
    private fun glyphs(logo: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        var cur = StringBuilder()
        var joinNext = false
        while (i < logo.length) {
            val cp = logo.codePointAt(i)
            val n = Character.charCount(cp)
            val cont = cp == 0x200D || cp in 0xFE00..0xFE0F || cp in 0x1F3FB..0x1F3FF || cp == 0x20E3
            val flagSecond = cp in 0x1F1E6..0x1F1FF && cur.isNotEmpty() &&
                cur.codePointAt(0) in 0x1F1E6..0x1F1FF && cur.codePointCount(0, cur.length) == 1
            if (cur.isEmpty() || cont || joinNext || flagSecond) {
                cur.appendCodePoint(cp)
            } else {
                out.add(cur.toString())
                cur = StringBuilder().appendCodePoint(cp)
            }
            joinNext = cp == 0x200D
            i += n
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    private fun logoView(title: String, sizeDp: Int, say: () -> String): View {
        val logo = logoOf(title)
        val v: View
        val parts = if (logo != null) glyphs(logo) else emptyList()
        if (parts.size >= 2) {
            // два значка в одном: основной во всю плитку, второй маленьким значком в углу; размер плитки стандартный
            val fl = FrameLayout(this)
            val main = TextView(this)
            main.text = parts[0]
            main.textSize = sizeDp * 0.55f
            main.gravity = Gravity.CENTER
            main.setTextColor(Color.WHITE)
            fl.addView(main, FrameLayout.LayoutParams(-1, -1))
            val badge = TextView(this)
            badge.text = parts.drop(1).joinToString("")
            badge.textSize = sizeDp * 0.26f
            badge.gravity = Gravity.CENTER
            badge.setTextColor(Color.WHITE)
            val bg = GradientDrawable()
            bg.shape = GradientDrawable.OVAL
            bg.setColor(Color.BLACK)
            bg.setStroke(dp(1), Color.WHITE)
            badge.background = bg
            val bs = dp((sizeDp * 0.4f).toInt())
            fl.addView(badge, FrameLayout.LayoutParams(bs, bs, Gravity.BOTTOM or Gravity.END))
            v = fl
        } else if (logo != null) {
            val tv = TextView(this)
            tv.text = logo
            tv.textSize = sizeDp * 0.55f
            tv.gravity = Gravity.CENTER
            tv.setTextColor(Color.WHITE)
            v = tv
        } else {
            val iv = ImageView(this)
            iv.setImageBitmap(IconFactory.monogram(plain(title), 160, false))
            iv.setPadding(dp(4), dp(4), dp(4), dp(4))
            v = iv
        }
        v.tag = TAG_LOGO
        v.minimumHeight = dp(sizeDp)
        v.layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        v.contentDescription = plain(title)
        v.setOnClickListener { speak(say()) }
        return v
    }

    /** Строка настройки: слева логотип, дальше элементы управления. */
    private fun iconCard(title: String, say: () -> String): LinearLayout {
        val c = card()
        c.orientation = LinearLayout.HORIZONTAL
        c.gravity = Gravity.CENTER_VERTICAL
        c.addView(logoView(title, 56, say))
        says[c] = say
        return c
    }

    private fun smallBtn(glyph: String, onClick: () -> Unit): TextView {
        val b = text(glyph, 24f, Color.WHITE, false)
        b.gravity = Gravity.CENTER
        val bg = GradientDrawable()
        bg.setColor(Color.rgb(34, 34, 34))
        bg.setStroke(dp(1), Color.GRAY)
        bg.cornerRadius = dp(12).toFloat()
        b.background = bg
        b.setOnClickListener { onClick() }
        b.layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { leftMargin = dp(8) }
        return b
    }

    private fun sectionRow(title: String): View {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(4), dp(14), dp(4), dp(4))
        row.addView(logoView(title, 40) { plain(title) })
        val line = View(this)
        line.setBackgroundColor(Color.DKGRAY)
        row.addView(line, LinearLayout.LayoutParams(0, dp(1), 1f).apply { leftMargin = dp(10) })
        says[row] = { plain(title) }
        return row
    }

    /**
     * Плитка действия: один логотип того же размера, что у включателей, без кнопки рядом.
     * Нажатие озвучивает название и текущее значение, долгое нажатие выполняет действие (выбор, ввод, запуск).
     */
    private fun actionTile(title: String, summary: String, value: String, onClick: () -> Unit): View {
        val say: () -> String = {
            plain(title) + (if (summary.isNotEmpty()) ". $summary" else "") +
                (if (value.isNotEmpty()) ". Сейчас: $value" else "")
        }
        val tile = logoView(title, 72, say)
        says[tile] = say
        toggles[tile] = onClick
        return tile
    }

    /**
     * Включатель без переключателя: только крупный логотип. Включено — логотип яркий, выключено — тусклый.
     * Нажатие озвучивает название и состояние, долгое нажатие переключает.
     */
    private fun switchTile(title: String, summary: String, checked: Boolean, sizeDp: Int, crossOff: Boolean = false, onChange: (Boolean) -> Unit): View {
        var state = checked
        val say: () -> String = {
            plain(title) + (if (summary.isNotEmpty()) ". $summary" else "") +
                ". " + (if (state) "Включено" else "Выключено")
        }
        val tile = logoView(title, sizeDp, say)
        // выключенный модуль перечёркнут, выключенная настройка притушена
        fun paintState() {
            if (crossOff) tile.foreground = if (state) null else CrossDrawable()
            else tile.alpha = if (state) 1f else OFF_ALPHA
        }
        paintState()
        says[tile] = say
        toggles[tile] = {
            state = !state
            paintState()
            onChange(state)
            speak(plain(title) + ". " + (if (state) "Включено" else "Выключено"))
        }
        return tile
    }

    // ------------------------------------------------------------ сетка
    // Включатели идут по четыре в ряд (только логотипы), кнопки, выбор и текст — по две; ползунки, картинки,
    // секции и виды модуля занимают всю строку.

    private var gridRow: LinearLayout? = null
    private var gridPer = 2

    private fun flushGrid() {
        gridRow?.let { while (it.childCount < gridPer) it.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
        gridRow = null
    }

    private fun addCompact(v: View, per: Int = 2) {
        var row = gridRow
        if (row == null || gridPer != per || row.childCount >= per) {
            flushGrid()
            row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.clipChildren = false
            content.addView(row, LinearLayout.LayoutParams(-1, -2))
            gridRow = row
            gridPer = per
        }
        v.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
        row.addView(v)
    }

    // ------------------------------------------------------------ элементы схемы

    private fun addItem(item: SettingItem, prefs: SharedPreferences) {
        when (item.type) {
            SettingItem.SECTION -> place(item, sectionRow(item.title), 0)
            SettingItem.SWITCH -> place(
                item,
                switchTile(item.title, item.summary, prefs.getBoolean(item.key, item.defInt == 1), 72) { on ->
                    prefs.edit().putBoolean(item.key, on).apply()
                    notifyModule(item.key)
                },
                4
            )
            SettingItem.SLIDER -> place(item, sliderTile(item, prefs), 4)
            SettingItem.CHOICE -> {
                val current = prefs.getInt(item.key, item.defInt).coerceIn(0, maxOf(0, item.options.size - 1))
                place(item, actionTile(item.title, item.summary, item.options.getOrElse(current) { "" }) {
                    choosePanel(item, current) { which ->
                        prefs.edit().putInt(item.key, which).apply()
                        notifyModule(item.key)
                        build()
                    }
                }, 4)
            }
            SettingItem.TEXT -> {
                val cur = prefs.getString(item.key, item.defStr) ?: item.defStr
                place(item, actionTile(item.title, item.summary, cur) {
                    askText(plain(item.title), cur) { value ->
                        prefs.edit().putString(item.key, value).apply()
                        notifyModule(item.key)
                        build()
                    }
                }, 4)
            }
            SettingItem.IMAGE -> place(item, imageRow(item), 0)
            SettingItem.APP_IMAGES -> place(item, actionTile(item.title, item.summary, "") {
                startActivity(
                    Intent(this, AppImagesActivity::class.java)
                        .putExtra(AppImagesActivity.EXTRA_MODULE, target)
                        .putExtra(AppImagesActivity.EXTRA_KEY, item.key)
                )
            }, 4)
            SettingItem.APP_PICKER -> {
                val cur = prefs.getString(item.key, item.defStr) ?: item.defStr
                place(item, actionTile(item.title, item.summary, pickerSummary(cur, "")) {
                    pickApps(item, prefs)
                }, 4)
            }
            SettingItem.MONITOR -> place(item, monitorRow(item), 0)
            SettingItem.CUSTOM -> {
                (monitorPlugin as? ISettingsViewProvider)?.let { provider ->
                    val view: View = try {
                        provider.createSettingsView(this, item.key)
                    } catch (t: Throwable) {
                        hint("Не удалось построить вид: " + t.message)
                    }
                    // вид модуля на всю ширину экрана: отступы списка (16 dp) компенсируются отрицательными полями
                    view.layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(-dp(16), 0, -dp(16), 0) }
                    place(item, view, 0)
                }
            }
            SettingItem.ACTION -> place(item, actionTile(item.title, item.summary, "") {
                notifyModule(item.key)
                im.manus.universalhost.HostToast.show(this, "Готово", Toast.LENGTH_SHORT)
            }, 4)
        }
    }

    // ------------------------------------------------------------ выбор приложений (APP_PICKER)

    private fun pickerPackages(csv: String): List<String> =
        csv.split(',', ';', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** Названия выбранных приложений; если пакет не установлен, показывается сам пакет. */
    private fun pickerSummary(csv: String, fallback: String): String {
        val pkgs = pickerPackages(csv)
        if (pkgs.isEmpty()) return fallback
        val pm = packageManager
        return pkgs.joinToString(", ") { p ->
            try {
                pm.getApplicationInfo(p, 0).loadLabel(pm).toString()
            } catch (e: Exception) {
                p
            }
        }
    }

    /** Список установленных приложений с галочками; выбранные сверху. Результат — пакеты через запятую. */
    private fun pickApps(item: SettingItem, prefs: SharedPreferences) {
        val chosen = LinkedHashSet<String>(pickerPackages(prefs.getString(item.key, item.defStr) ?: item.defStr))
        Thread {
            val pm = packageManager
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val seen = HashSet<String>()
            val apps = ArrayList<Pair<String, String>>()        // пакет, название
            for (ri in pm.queryIntentActivities(launcher, 0)) {
                val pkg = ri.activityInfo.packageName
                if (seen.add(pkg)) apps.add(Pair(pkg, ri.loadLabel(pm).toString()))
            }
            apps.sortWith(compareBy<Pair<String, String>>({ !chosen.contains(it.first) }, { it.second.lowercase() }))
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                val checked = BooleanArray(apps.size) { chosen.contains(apps[it].first) }
                appsPanel(item, apps.map { it.second }, checked) {
                    val result = ArrayList<String>()
                    // пакеты, которых нет в списке запуска (например, введённые раньше), не теряем
                    for (p in chosen) if (apps.none { it.first == p }) result.add(p)
                    for (k in apps.indices) if (checked[k]) result.add(apps[k].first)
                    prefs.edit().putString(item.key, result.joinToString(",")).apply()
                    notifyModule(item.key)
                    build()
                }
            }
        }.start()
    }

    /**
     * Ползунок спрятан внутри значка: нажатие озвучивает название и значение, долгое нажатие открывает панель
     * с ползунком (и кнопками «−» «+» для шага) внизу экрана.
     */
    private fun sliderTile(item: SettingItem, prefs: SharedPreferences): View {
        val say: () -> String = {
            val cur = prefs.getInt(item.key, item.defInt).coerceIn(item.min, item.max)
            plain(item.title) + (if (item.summary.isNotEmpty()) ". " + item.summary else "") + ". Сейчас: " + cur
        }
        val tile = logoView(item.title, 72, say)
        says[tile] = say
        toggles[tile] = { sliderPanel(item, prefs) }
        return tile
    }

    private fun sliderPanel(item: SettingItem, prefs: SharedPreferences) {
        val steps = (item.max - item.min) / item.step
        val cur = prefs.getInt(item.key, item.defInt).coerceIn(item.min, item.max)
        openPanel(Gravity.BOTTOM) { box, close ->
            val head = LinearLayout(this)
            head.orientation = LinearLayout.HORIZONTAL
            head.gravity = Gravity.CENTER_VERTICAL
            val value = text(cur.toString(), 28f, Color.WHITE, true)
            head.addView(logoView(item.title, 56) { plain(item.title) + ". Сейчас: " + value.text })
            head.addView(value, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(16) })
            head.addView(smallBtn("✕") { close() })
            box.addView(head)

            val bar = SeekBar(this)
            bar.max = steps
            bar.progress = (cur - item.min) / item.step
            val white = ColorStateList.valueOf(Color.WHITE)
            bar.progressTintList = white
            bar.thumbTintList = white
            bar.progressBackgroundTintList = ColorStateList.valueOf(Color.GRAY)

            fun valueOf(progress: Int) = item.min + progress * item.step
            fun commit() {
                prefs.edit().putInt(item.key, valueOf(bar.progress)).apply()
                notifyModule(item.key)      // применяем один раз, когда палец отпущен
                speak(plain(item.title) + ". " + valueOf(bar.progress))
            }
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                    value.text = valueOf(progress).toString()
                }

                override fun onStartTrackingTouch(sb: SeekBar) {}

                override fun onStopTrackingTouch(sb: SeekBar) { commit() }
            })
            val line = LinearLayout(this)
            line.orientation = LinearLayout.HORIZONTAL
            line.gravity = Gravity.CENTER_VERTICAL
            line.setPadding(0, dp(12), 0, 0)
            line.addView(smallBtn("−") {
                if (bar.progress > 0) { bar.progress = bar.progress - 1; value.text = valueOf(bar.progress).toString(); commit() }
            })
            line.addView(bar, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(8); rightMargin = dp(8) })
            line.addView(smallBtn("+") {
                if (bar.progress < steps) { bar.progress = bar.progress + 1; value.text = valueOf(bar.progress).toString(); commit() }
            })
            box.addView(line)
        }
    }

    private fun imageRow(item: SettingItem): View {
        val path = ModuleStorage.imagePath(this, target, item.key)
        val row = iconCard(item.title) {
            plain(item.title) + (if (item.summary.isNotEmpty()) ". " + item.summary else "")
        }
        toggles[row] = { pickImage(item.key) }   // долгое нажатие на строку открывает выбор картинки
        val thumb = ImageView(this)
        thumb.setBackgroundColor(Color.rgb(40, 40, 40))
        path?.let { ModuleStorage.loadBitmap(it, 96) }?.let { thumb.setImageBitmap(it) }
        thumb.setOnClickListener { pickImage(item.key) }
        row.addView(thumb, LinearLayout.LayoutParams(dp(48), dp(48)).apply { leftMargin = dp(12) })
        // крупные видимые кнопки: выбрать одну картинку или (для циферблата) папку с картинками
        val folderKey = item.key + "_folder"
        val hasFolder = ModuleStorage.prefs(this, target).getString(folderKey, null) != null
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        val big = { label: String, act: () -> Unit ->
            val b = button(label, act)
            b.textSize = 18f
            col.addView(b, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(4); bottomMargin = dp(4) })
        }
        big("🖼 Картинка") { pickImage(item.key) }
        if (item.key == "wallpaper_image") big(if (hasFolder) "📁 Папка ✓" else "📁 Папка") { pickFolder(item.key) }
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12); rightMargin = dp(8) })
        if (path != null || hasFolder) {
            row.addView(button("↺") {
                ModuleStorage.prefs(this, target).edit().remove(folderKey).apply()
                ModuleStorage.clearImage(this, target, item.key)
                notifyModule(item.key)
                build()
            })
        }
        row.setOnClickListener { pickImage(item.key) }
        return row
    }

    // ------------------------------------------------------------ вспомогательные виды

    private fun card(): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.setPadding(dp(14), dp(12), dp(14), dp(12))
        c.setBackgroundColor(Color.rgb(26, 26, 26))
        c.layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) }
        return c
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean): TextView {
        val t = TextView(this)
        t.text = s
        t.textSize = size
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, android.graphics.Typeface.BOLD)
        return t
    }

    private fun hint(s: String) = text(s, 14f, Color.GRAY, false).apply { setPadding(dp(4), dp(12), 0, 0) }

    private fun labels(title: String, summary: String): LinearLayout {
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.addView(text(title, 17f, Color.WHITE, false))
        if (summary.isNotEmpty()) col.addView(text(summary, 13f, Color.LTGRAY, false))
        return col
    }

    private fun button(label: String, onClick: () -> Unit): TextView {
        val b = text(label, 14f, Color.WHITE, false)
        b.gravity = Gravity.CENTER
        b.setPadding(dp(12), dp(8), dp(12), dp(8))
        val bg = GradientDrawable()
        bg.setColor(Color.TRANSPARENT)
        bg.setStroke(dp(1), Color.WHITE)
        bg.cornerRadius = dp(8).toFloat()
        b.background = bg
        b.setOnClickListener { onClick() }
        b.layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) }
        return b
    }

    private fun askText(title: String, current: String, onOk: (String) -> Unit) {
        openPanel(Gravity.BOTTOM) { box, close ->
            box.addView(text(title, 18f, Color.WHITE, true))
            val input = EditText(this)
            input.setText(current)
            input.setSelection(input.text.length)
            input.setTextColor(Color.WHITE)
            input.setHintTextColor(Color.GRAY)
            input.backgroundTintList = ColorStateList.valueOf(Color.WHITE)
            box.addView(input, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            box.addView(buttonsRow(
                "✕ Отмена" to { close() },
                "OK" to { close(); onOk(input.text.toString()) }
            ))
            input.requestFocus()
            input.post {
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, 0)
            }
        }
    }

    // ------------------------------------------------------------ панели вместо системных диалогов
    // Системное окно на части телефонов рисуется белым шрифтом на белом фоне. Панель лежит внутри окна
    // настроек и красится явно: чёрный фон, белый текст, белая рамка. Закрывается кнопкой, касанием вне панели
    // и кнопкой «Назад».

    private fun closePanel() {
        panel?.let { root.removeView(it) }
        panel = null
    }

    private fun openPanel(gravity: Int, fill: (LinearLayout, () -> Unit) -> Unit) {
        closePanel()
        val scrim = FrameLayout(this)
        scrim.setBackgroundColor(0xB3000000.toInt())
        scrim.isClickable = true
        scrim.setOnClickListener { closePanel() }
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.isClickable = true          // касание внутри панели не закрывает её
        box.setPadding(dp(16), dp(16), dp(16), dp(16))
        val bg = GradientDrawable()
        bg.setColor(Color.rgb(17, 17, 17))
        bg.setStroke(dp(1), Color.WHITE)
        bg.cornerRadius = dp(12).toFloat()
        box.background = bg
        scrim.addView(box, FrameLayout.LayoutParams(-1, -2, gravity).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) })
        root.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        panel = scrim
        fill(box) { closePanel() }
    }

    /** ScrollView, который не выше [cap] пикселей: длинный список в панели прокручивается, короткий не растягивается. */
    private inner class CappedScroll(private val cap: Int) : ScrollView(this@ModuleSettingsActivity) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
        }
    }

    private fun buttonsRow(vararg items: Pair<String, () -> Unit>): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.setPadding(0, dp(12), 0, 0)
        for ((i, entry) in items.withIndex()) {
            val b = text(entry.first, 18f, Color.WHITE, false)
            b.gravity = Gravity.CENTER
            b.setPadding(dp(12), dp(12), dp(12), dp(12))
            val bg = GradientDrawable()
            bg.setColor(if (i == items.size - 1) Color.rgb(51, 51, 51) else Color.TRANSPARENT)
            bg.setStroke(dp(1), Color.WHITE)
            bg.cornerRadius = dp(8).toFloat()
            b.background = bg
            val action = entry.second
            b.setOnClickListener { action() }
            row.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = dp(8) })
        }
        return row
    }

    /** Выбор одного из вариантов (SettingItem.CHOICE): список строк, выбранный отмечен «●». */
    private fun choosePanel(item: SettingItem, current: Int, onPick: (Int) -> Unit) {
        openPanel(Gravity.BOTTOM) { box, close ->
            box.addView(text(plain(item.title), 18f, Color.WHITE, true))
            val list = LinearLayout(this)
            list.orientation = LinearLayout.VERTICAL
            for ((i, opt) in item.options.withIndex()) {
                val r = text((if (i == current) "● " else "○ ") + opt, 20f, Color.WHITE, i == current)
                r.setPadding(dp(8), dp(12), dp(8), dp(12))
                r.setOnClickListener { close(); onPick(i) }
                list.addView(r)
            }
            val sc = CappedScroll((resources.displayMetrics.heightPixels * 0.6f).toInt())
            sc.addView(list)
            box.addView(sc, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
    }

    /** Список приложений с отметками (APP_PICKER); [checked] меняется на месте, «Готово» вызывает [onDone]. */
    private fun appsPanel(item: SettingItem, labels: List<String>, checked: BooleanArray, onDone: () -> Unit) {
        openPanel(Gravity.BOTTOM) { box, close ->
            box.addView(text(plain(item.title), 18f, Color.WHITE, true))
            val list = LinearLayout(this)
            list.orientation = LinearLayout.VERTICAL
            for (i in labels.indices) {
                val r = text((if (checked[i]) "☑ " else "☐ ") + labels[i], 18f, Color.WHITE, false)
                r.setPadding(dp(8), dp(11), dp(8), dp(11))
                r.setOnClickListener {
                    checked[i] = !checked[i]
                    r.text = (if (checked[i]) "☑ " else "☐ ") + labels[i]
                }
                list.addView(r)
            }
            val sc = CappedScroll((resources.displayMetrics.heightPixels * 0.65f).toInt())
            sc.addView(list)
            box.addView(sc, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            box.addView(buttonsRow(
                "✕ Отмена" to { close() },
                "Готово" to { close(); onDone() }
            ))
        }
    }

    private fun notifyModule(key: String) {
        if (folderId == null) CoreAccessibilityService.instance?.notifySettingChanged(target, key)
    }

    // ------------------------------------------------------------ выбор картинки

    private fun pickImage(key: String) {
        pendingKey = key
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_IMAGE)
        } catch (e: Exception) {
            im.manus.universalhost.HostToast.show(this, "Не найдено приложение для выбора картинки", Toast.LENGTH_LONG)
        }
    }

    private fun pickFolder(key: String) {
        pendingKey = key
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_TREE)
        } catch (e: Exception) {
            im.manus.universalhost.HostToast.show(this, "Не найдено приложение для выбора папки", Toast.LENGTH_LONG)
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_TREE) {
            val tree = data?.data
            val treeKey = pendingKey
            if (resultCode != RESULT_OK || tree == null || treeKey == null) return
            try {
                contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                ModuleStorage.prefs(this, target).edit().putString(treeKey + "_folder", tree.toString()).apply()
                notifyModule(treeKey)
            } catch (e: Exception) {
                im.manus.universalhost.HostToast.show(this, "Не удалось открыть папку", Toast.LENGTH_LONG)
            }
            build()
            return
        }
        if (requestCode != REQ_IMAGE || resultCode != RESULT_OK) return
        val uri = data?.data
        val key = pendingKey
        if (uri == null || key == null) return
        if (ModuleStorage.saveImage(this, target, key, uri)) {
            if (key == ModuleStorage.KEY_ICON) ModuleShortcuts.refresh(this, target)   // ярлык на рабочем столе тоже
            ModuleStorage.prefs(this, target).edit().remove(key + "_folder").apply()   // выбрана одна картинка — папка не нужна
            notifyModule(key)
        } else {
            im.manus.universalhost.HostToast.show(this, "Не удалось прочитать картинку", Toast.LENGTH_LONG)
        }
        build()
    }
}

private class CrossDrawable : android.graphics.drawable.Drawable() {
    override fun draw(canvas: android.graphics.Canvas) = IconFactory.drawCross(canvas, android.graphics.RectF(bounds))
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
