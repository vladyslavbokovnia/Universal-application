package im.manus.universalhost

import android.app.Activity
import android.content.ComponentName
import android.os.Bundle
import android.widget.Toast

/** Нажатие на ярлык: включает выбранную службу специальных возможностей, повторное выключает. Без интерфейса. */
class AccessibilityToggleActivity : Activity() {

    companion object {
        const val PREFS = "accessibility_shortcuts"
        const val EXTRA_SERVICE = "service"
        const val EXTRA_KEY = "key"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val flat = intent?.getStringExtra(EXTRA_SERVICE)
        val service = flat?.let { ComponentName.unflattenFromString(it) }
        val key = getSharedPreferences(PREFS, MODE_PRIVATE).getString(flat, null)
        if (service == null || key == null || key != intent.getStringExtra(EXTRA_KEY)) {
            finish()
            return
        }
        val app = applicationContext
        Thread {
            val on = !ShizukuBridge.isServiceEnabled(app, service)
            // процесс мог только что запуститься: без WRITE_SECURE_SETTINGS ждём связь с Shizuku
            var waited = 0
            while (!ShizukuBridge.hasSecureSettings(app) && !ShizukuBridge.hasPermission() && waited < 2000) {
                Thread.sleep(100)
                waited += 100
            }
            val ok = ShizukuBridge.setServiceEnabled(app, service, on)
            val name = try {
                packageManager.getServiceInfo(service, 0).loadLabel(packageManager).toString()
            } catch (t: Throwable) {
                service.shortClassName
            }
            runOnUiThread {
                val message = when {
                    !ok -> "Не получилось: нужен Shizuku или WRITE_SECURE_SETTINGS"
                    on -> "Включено: $name"
                    else -> "Выключено: $name"
                }
                if (!on && service.className == CoreAccessibilityService::class.java.name) {
                    Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
                } else {
                    HostToast.show(app, message, Toast.LENGTH_SHORT)
                }
                finish()
                overridePendingTransition(0, 0)
            }
        }.start()
    }
}
