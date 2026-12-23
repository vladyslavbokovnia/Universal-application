package im.manus.universalhost

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.accessibility.AccessibilityManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.UUID

/**
 * Список всех служб специальных возможностей на весь экран (не всплывающее окно: там белое на белом).
 * Выбранная служба получает ярлык-выключатель: для Micro Gesture (CREATE_SHORTCUT) или на рабочий стол.
 * Цвета заданы прямо здесь и не зависят от темы телефона.
 */
class AccessibilityPickerActivity : Activity() {

    private class Service(val component: ComponentName, val title: String, val app: String, val icon: Drawable)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        val d = resources.displayMetrics.density
        fun px(v: Int) = (v * d).toInt()
        fun text(value: String, size: Float, color: Int) = TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
        }

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(text("Какую службу включать и выключать ярлыком?", 20f, Color.WHITE).apply {
            setPadding(px(16), px(16), px(16), px(12))
        })
        for (s in services()) {
            val on = ShizukuBridge.isServiceEnabled(this, s.component)
            val labels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            labels.addView(text(s.title, 18f, Color.WHITE))
            labels.addView(text(s.app + if (on) " · включена" else " · выключена", 14f, 0xFFB0B0B0.toInt()))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(16), px(14), px(16), px(14))
                isClickable = true
                isFocusable = true
                setOnClickListener { choose(s) }
            }
            row.addView(ImageView(this).apply { setImageDrawable(s.icon) }, LinearLayout.LayoutParams(px(44), px(44)))
            row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = px(14) })
            list.addView(row)
        }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF121212.toInt())
            isFillViewport = true
            fitsSystemWindows = true
            if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
            addView(list)
        }
        setContentView(scroll)
    }

    private fun services(): List<Service> {
        val manager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        return manager.installedAccessibilityServiceList.mapNotNull { info ->
            val si = info.resolveInfo?.serviceInfo ?: return@mapNotNull null
            Service(
                ComponentName(si.packageName, si.name),
                info.resolveInfo.loadLabel(packageManager).toString(),
                si.applicationInfo.loadLabel(packageManager).toString(),
                si.applicationInfo.loadIcon(packageManager)
            )
        }.sortedBy { it.title.lowercase() }
    }

    private fun choose(s: Service) {
        val flat = s.component.flattenToString()
        // ключ знает только созданный ярлык: чужое приложение не сможет переключать службы через выключатель
        val prefs = getSharedPreferences(AccessibilityToggleActivity.PREFS, MODE_PRIVATE)
        val key = prefs.getString(flat, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(flat, it).apply()
        }
        val launch = Intent(Intent.ACTION_VIEW)
            .setClassName(packageName, AccessibilityToggleActivity::class.java.name)
            .putExtra(AccessibilityToggleActivity.EXTRA_SERVICE, flat)
            .putExtra(AccessibilityToggleActivity.EXTRA_KEY, key)
        val bitmap = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
        s.icon.setBounds(0, 0, 192, 192)
        s.icon.draw(Canvas(bitmap))

        if (intent?.action == Intent.ACTION_CREATE_SHORTCUT) {
            setResult(
                RESULT_OK, Intent()
                    .putExtra(Intent.EXTRA_SHORTCUT_INTENT, launch)
                    .putExtra(Intent.EXTRA_SHORTCUT_NAME, s.title)
                    .putExtra(Intent.EXTRA_SHORTCUT_ICON, bitmap)
            )
        } else {
            val sm = if (Build.VERSION.SDK_INT >= 26) getSystemService(ShortcutManager::class.java) else null
            if (Build.VERSION.SDK_INT >= 26 && sm != null && sm.isRequestPinShortcutSupported) {
                val info = ShortcutInfo.Builder(this, "a11y_$flat")
                    .setShortLabel(s.title)
                    .setIcon(Icon.createWithBitmap(bitmap))
                    .setIntent(launch)
                    .build()
                sm.requestPinShortcut(info, null)
            } else {
                im.manus.universalhost.HostToast.show(this, "Лаунчер не умеет ярлыки", Toast.LENGTH_SHORT)
            }
        }
        finish()
    }
}
