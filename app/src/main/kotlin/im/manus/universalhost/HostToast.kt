package im.manus.universalhost

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.ceil

/**
 * Всплывающие сообщения хоста и модулей без фона: текст и emoji с контуром.
 * Окно: через службу специальных возможностей, иначе через разрешение «поверх других окон»,
 * иначе обычный системный Toast.
 */
object HostToast {
    private const val PREFS = "host_toast"
    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var manager: WindowManager? = null
    private val hide = Runnable { remove() }

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @JvmStatic
    fun show(context: Context?, text: CharSequence?, length: Int) {
        if (context == null || text == null) return
        main.post {
            if (prefs(context).getBoolean("system", false) || !overlay(context, text, length)) {
                Toast.makeText(context.applicationContext, text, length).show()
            }
        }
    }

    private fun remove() {
        main.removeCallbacks(hide)
        val v = view ?: return
        try { manager?.removeViewImmediate(v) } catch (t: Throwable) { }
        view = null
        manager = null
    }

    private fun overlay(context: Context, text: CharSequence, length: Int): Boolean {
        remove()
        val service = CoreAccessibilityService.instance
        val c: Context = service ?: context.applicationContext
        val type = when {
            service != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            !Settings.canDrawOverlays(c) -> return false
            Build.VERSION.SDK_INT >= 26 -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }
        val p = prefs(c)
        val position = p.getInt("position", 0)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.CENTER_HORIZONTAL or when (position) {
            1 -> Gravity.CENTER_VERTICAL
            2 -> Gravity.TOP
            else -> Gravity.BOTTOM
        }
        params.y = if (position == 1) 0 else (64 * c.resources.displayMetrics.density).toInt()
        params.windowAnimations = 0
        if (Build.VERSION.SDK_INT >= 31 && service == null) params.alpha = 0.8f
        return try {
            val wm = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val v = OutlineText(c, text, p.getInt("size", 1), p.getBoolean("dark", false))
            try {
                wm.addView(v, params)
            } catch (first: Throwable) {
                // Некоторые прошивки отклоняют TYPE_ACCESSIBILITY_OVERLAY для вызова из
                // динамического DEX-модуля. Повторяем показ обычным прозрачным overlay,
                // вместо того чтобы HostToast.show() переключался на белый системный Toast.
                if (service == null || !Settings.canDrawOverlays(c) || Build.VERSION.SDK_INT < 26) {
                    throw first
                }
                val fallback = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT
                )
                fallback.gravity = params.gravity
                fallback.y = params.y
                fallback.windowAnimations = 0
                if (Build.VERSION.SDK_INT >= 31) fallback.alpha = 0.8f
                wm.addView(v, fallback)
            }
            view = v
            manager = wm
            val base = if (length == Toast.LENGTH_LONG) 3500L else 2000L
            main.postDelayed(hide, base * (p.getInt("time", 0) + 1))
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** Ряд значков настроек; нажатие меняет значение и показывает пример. */
    fun settingsPanel(c: Context): View {
        val row = LinearLayout(c)
        row.orientation = LinearLayout.HORIZONTAL
        val d = c.resources.displayMetrics.density
        fun tile(label: () -> String, description: String, change: () -> Unit) {
            val t = TextView(c)
            t.text = label()
            t.contentDescription = description
            t.gravity = Gravity.CENTER
            t.setTextColor(Color.WHITE)
            t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22f)
            t.setOnClickListener {
                change()
                t.text = label()
                show(c, "✅ 🎧 ⬇️ Пример уведомления", Toast.LENGTH_SHORT)
            }
            row.addView(t, LinearLayout.LayoutParams(0, (56 * d).toInt(), 1f))
        }
        val p = prefs(c)
        fun next(key: String, count: Int) = p.edit().putInt(key, (p.getInt(key, if (key == "size") 1 else 0) + 1) % count).apply()
        fun flip(key: String) = p.edit().putBoolean(key, !p.getBoolean(key, false)).apply()
        tile({ if (p.getBoolean("system", false)) "📱" else "🫥" }, "Прозрачные или системные") { flip("system") }
        tile({ if (p.getBoolean("dark", false)) "⚫" else "⚪" }, "Цвет текста") { flip("dark") }
        tile({ listOf("🔡", "🔤", "🔠")[p.getInt("size", 1)] }, "Размер") { next("size", 3) }
        tile({ listOf("⬇️", "⏺️", "⬆️")[p.getInt("position", 0)] }, "Положение") { next("position", 3) }
        tile({ listOf("1️⃣", "2️⃣", "3️⃣")[p.getInt("time", 0)] }, "Длительность") { next("time", 3) }
        return row
    }

    /** Текст рисуется в картинку, контур строится по её силуэту, поэтому он есть и у emoji. */
    private class OutlineText(c: Context, text: CharSequence, size: Int, dark: Boolean) : View(c) {
        private val image: Bitmap
        private val mask: Bitmap
        private val edge = 2f * c.resources.displayMetrics.density
        private val halo = Paint(Paint.ANTI_ALIAS_FLAG)

        init {
            val m = c.resources.displayMetrics
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
            paint.color = if (dark) Color.BLACK else Color.WHITE
            paint.isFakeBoldText = true
            paint.textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, listOf(15f, 19f, 25f)[size.coerceIn(0, 2)], m)
            val max = m.widthPixels - (40 * m.density).toInt()
            val width = minOf(ceil(Layout.getDesiredWidth(text, paint)).toInt() + 1, max)
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .build()
            val pad = ceil(edge).toInt() + 1
            image = Bitmap.createBitmap(width + pad * 2, layout.height + pad * 2, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(image)
            canvas.translate(pad.toFloat(), pad.toFloat())
            layout.draw(canvas)
            mask = image.extractAlpha()
            halo.color = if (dark) Color.WHITE else Color.BLACK
            contentDescription = text
        }

        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(image.width, image.height)

        override fun onDraw(canvas: Canvas) {
            for (x in -1..1) for (y in -1..1) {
                if (x != 0 || y != 0) canvas.drawBitmap(mask, x * edge, y * edge, halo)
            }
            canvas.drawBitmap(image, 0f, 0f, null)
        }
    }
}
