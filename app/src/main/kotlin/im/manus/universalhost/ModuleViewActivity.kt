package im.manus.universalhost

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import kotlin.math.hypot

/**
 * Главное окно модуля (PWA-стиль): отдельная карточка в недавних со значком и именем модуля, внутри только
 * вид модуля (IMainViewProvider): сетка списка загрузок или сетка треков плеера. Настройки открываются
 * шестерёнкой в нижнем углу поверх списка. Окно записывается в реестр ModuleWindows, поэтому его видит и модуль «Недавние».
 */
class ModuleViewActivity : Activity() {

    companion object {
        const val EXTRA_TARGET = "target"

        /** Интент, который открывает (или поднимает) окно модуля [name]: одна карточка в недавних на модуль. */
        @JvmStatic
        fun intentFor(context: Context, name: String): Intent =
            Intent(context, ModuleViewActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                data = Uri.parse("moduleview://" + Uri.encode(name))
                putExtra(EXTRA_TARGET, name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
            }
    }

    private var target: String = ""
    private var plugin: IPlugin? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val t = intent.getStringExtra(EXTRA_TARGET) ?: intent.data?.host?.let { Uri.decode(it) }
        if (t == null) {
            finish()
            return
        }
        target = t
        title = t
        try {
            setTaskDescription(android.app.ActivityManager.TaskDescription(t, ModuleWindows.icon(this, t, 192), Color.BLACK))
        } catch (e: Throwable) { }

        plugin = try { PluginRegistry.find(this, t) } catch (e: Throwable) { null }
        val view = try { (plugin as? IMainViewProvider)?.createMainView(this) } catch (e: Throwable) { null }
        if (view == null) {
            openSettings()
            finish()
            return
        }

        val d = resources.displayMetrics.density
        val body: View = if (view is ScrollView) view else ScrollView(this).apply { addView(view) }

        // Шестерёнка крупнее и проще для нажатия: 64dp вместо 52dp, а срабатывает на отпускание даже если палец
        // сместился до 40dp (обычный onClick в таких случаях отменяется: это на e-ink и при неточном касании часто)
        val gearSize = (64 * d).toInt()
        val slop = 40 * d

        fun makeGear(): FrameLayout {
            val gear = FrameLayout(this)
            val ring = GradientDrawable()
            ring.shape = GradientDrawable.OVAL
            ring.setColor(Color.TRANSPARENT)                      // шестерёнка прозрачная: ролики видны под ней
            ring.setStroke((1 * d).toInt().coerceAtLeast(1), Color.WHITE)
            val halo = GradientDrawable()
            halo.shape = GradientDrawable.OVAL
            halo.setColor(Color.TRANSPARENT)
            halo.setStroke((3 * d).toInt(), Color.BLACK)
            gear.background = android.graphics.drawable.LayerDrawable(arrayOf(halo, ring))
            gear.contentDescription = "Настройки модуля"
            gear.setOnClickListener { openSettings() }       // для спецвозможностей (клик без касания)
            var downX = 0f
            var downY = 0f
            gear.setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        v.isPressed = true
                    }
                    MotionEvent.ACTION_UP -> {
                        v.isPressed = false
                        if (hypot(e.rawX - downX, e.rawY - downY) < slop) openSettings()
                    }
                    MotionEvent.ACTION_CANCEL -> v.isPressed = false
                }
                true
            }
            val glyph = GlyphView(this, GlyphView.GEAR)
            glyph.alpha = 0.85f
            glyph.isClickable = false       // GlyphView по умолчанию кликабелен и съедал касания в центре шестерёнки
            gear.addView(glyph, FrameLayout.LayoutParams(-1, -1))
            gear.setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
            return gear
        }

        val bar: View? = try { (plugin as? IMainBarProvider)?.createBottomBar(this) } catch (e: Throwable) { null }
        if (bar != null) {
            // список на всё окно, нижняя панель модуля лежит поверх него и прозрачна: ролики видны под ней, пока прокручиваются;
            // шестерёнка в правом углу панели
            val root = FrameLayout(this)
            root.setBackgroundColor(Color.BLACK)
            root.addView(body, FrameLayout.LayoutParams(-1, -1))
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.addView(bar, LinearLayout.LayoutParams(0, -2, 1f))
            // панель с тегом own_gear держит настройки сама, в конце прокрутки
            if (bar.tag != "own_gear") row.addView(makeGear(), LinearLayout.LayoutParams(gearSize, gearSize).apply {
                setMargins((4 * d).toInt(), (4 * d).toInt(), (8 * d).toInt(), (4 * d).toInt())
            })
            root.addView(row, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            // последний ряд списка можно прокрутить выше панели
            (body as? android.view.ViewGroup)?.clipToPadding = false
            body.setPadding(body.paddingLeft, body.paddingTop, body.paddingRight, (72 * d).toInt())
            setContentView(root)
        } else {
            // список на всё окно; шестерёнка не занимает полосу, а лежит в нижнем углу поверх списка
            val root = FrameLayout(this)
            root.setBackgroundColor(Color.BLACK)
            root.addView(body, FrameLayout.LayoutParams(-1, -1))
            root.addView(makeGear(), FrameLayout.LayoutParams(gearSize, gearSize, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, (12 * d).toInt(), (12 * d).toInt())
            })
            setContentView(root)
        }
    }

    private fun openSettings() {
        startActivity(
            Intent(this, ModuleSettingsActivity::class.java)
                .putExtra(ModuleSettingsActivity.EXTRA_TARGET, target)
        )
    }

    override fun onResume() {
        super.onResume()
        CoreAccessibilityService.instance?.refreshIfStale()
        if (reloadIfModuleUpdated()) return
        if (target.isNotEmpty()) {
            ModuleWindows.record(this, target, Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        HostRecents.hideHostCard(this)
    }

    /** .dex модуля заменили, пока окно было открыто: пересоздаём окно, чтобы вид строился из новой версии. */
    private fun reloadIfModuleUpdated(): Boolean {
        val held = plugin ?: return false
        if (target.isEmpty()) return false
        val current = try { PluginRegistry.find(this, target) } catch (e: Throwable) { null }
        if (current == null || current === held) return false
        recreate()
        return true
    }
}
