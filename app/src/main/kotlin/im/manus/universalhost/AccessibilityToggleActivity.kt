package im.manus.universalhost

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast

/**
 * Ярлык «выключатель специальной возможности»: нажатие включает службу хоста, повторное выключает.
 * Работает из списка ярлыков приложения, с рабочего стола и из Micro Gesture (App shortcut, CREATE_SHORTCUT).
 */
class AccessibilityToggleActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == Intent.ACTION_CREATE_SHORTCUT) {
            val launch = Intent(Intent.ACTION_VIEW)
                .setClassName(packageName, AccessibilityToggleActivity::class.java.name)
            setResult(
                RESULT_OK, Intent()
                    .putExtra(Intent.EXTRA_SHORTCUT_INTENT, launch)
                    .putExtra(Intent.EXTRA_SHORTCUT_NAME, getString(R.string.cmd_accessibility_toggle))
                    .putExtra(
                        Intent.EXTRA_SHORTCUT_ICON_RESOURCE,
                        Intent.ShortcutIconResource.fromContext(this, R.drawable.ic_accessibility_toggle)
                    )
            )
            finish()
            return
        }
        val app = applicationContext
        Thread {
            val turnOff = ShizukuBridge.isAccessibilityEnabled(app)
            // процесс мог только что запуститься: без WRITE_SECURE_SETTINGS ждём связь с Shizuku
            val needShizuku = !ShizukuBridge.hasSecureSettings(app) &&
                !(turnOff && CoreAccessibilityService.instance != null)
            var waited = 0
            while (needShizuku && !ShizukuBridge.hasPermission() && waited < 2000) {
                Thread.sleep(100)
                waited += 100
            }
            val ok = if (turnOff) ShizukuBridge.disableAccessibility(app) else ShizukuBridge.ensureAccessibility(app)
            runOnUiThread {
                val text = when {
                    !ok -> "Не получилось: переключите службу в настройках"
                    turnOff -> "Специальные возможности выключены"
                    else -> "Специальные возможности включены"
                }
                Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
                if (!ok) {
                    try {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    } catch (t: Throwable) { }
                }
                finish()
                overridePendingTransition(0, 0)
            }
        }.start()
    }
}
