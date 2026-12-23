package im.manus.universalhost

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Единый отчёт для диагностики: заголовок приложения и отчёты всех работающих модулей.
 * Модуль участвует, если у него есть открытый метод `String diagnosticsReport()`; интерфейс не нужен,
 * поэтому модули можно обновлять отдельно от приложения.
 *
 * Куда отчёт уходит на GitHub:
 *  - без токена (по умолчанию): через браузер. Отчёт копируется в буфер (это делает кнопка диагностики),
 *    а спустя полторы секунды открывается страница нового обращения (issue) в репозитории. Вход в GitHub (в том
 *    числе «через Google») делается в браузере самим пользователем, приложение ничего не хранит.
 *  - с токеном (если он уже сохранён в настройках модуля Linux): сразу в ветку device-logs (см. DiagnosticsUpload).
 * Вызывать не из главного потока.
 */
object DiagnosticsCollector {
    @JvmOverloads
    fun collect(ctx: Context, force: Boolean = false): String {
        val sb = StringBuilder()
        val ver = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (t: Throwable) { "?" }
        sb.append("Universal host ").append(ver).append(" · Android ").append(Build.VERSION.RELEASE)
            .append(" · ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        val plugins = try { PluginRegistry.scan(ctx) } catch (t: Throwable) { emptyList() }
        var any = false
        for (p in plugins) {
            val text = try {
                p.javaClass.getMethod("diagnosticsReport").invoke(p) as? String
            } catch (t: NoSuchMethodException) { null } catch (t: Throwable) { "ошибка отчёта: $t" }
            if (text.isNullOrBlank()) continue
            any = true
            sb.append("\n######## ").append(p.name).append(" v").append(p.version).append(" ########\n").append(text.trim()).append('\n')
        }
        if (!any) sb.append("\nНи один модуль не передал отчёт (модули обновляются кнопкой «модули»).\n")
        val report = sb.toString()
        val sendOn = ctx.getSharedPreferences("module_GitHub", Context.MODE_PRIVATE).getBoolean("auto_send", true)
        if (!force && !sendOn) {
            return report + "\n(Отправка на GitHub выключена: модуль GitHub, «Отправлять диагностику»)\n"
        }
        if (!DiagnosticsUpload.configured(ctx)) {
            openIssuePage(ctx)
            return report + "\n(GitHub: через браузер. Отчёт в буфере обмена: вставьте его в новое обращение и нажмите Submit new issue)\n"
        }
        val r = DiagnosticsUpload.upload(ctx, report)
        val line = if (r.ok) "✅ Отправлено на GitHub: " + r.message else "⚠️ На GitHub не отправлено: " + r.message
        try {
            Handler(Looper.getMainLooper()).post { im.manus.universalhost.HostToast.show(ctx, line, Toast.LENGTH_LONG) }
        } catch (t: Throwable) { }
        return report + "\n" + line + "\n"
    }

    /**
     * Открывает страницу нового обращения в браузере. Задержка нужна, чтобы кнопка диагностики успела копировать
     * отчёт в буфер до того, как приложение уйдёт на задний план.
     */
    private fun openIssuePage(ctx: Context) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val title = "Диагностика " + Build.MODEL + " " + stamp
        val body = "Вставьте отчёт из буфера обмена вместо этой строки (долгое нажатие, Вставить) и нажмите Submit new issue."
        val url = "https://github.com/" + DiagnosticsUpload.DEFAULT_REPO + "/issues/new?title=" +
            Uri.encode(title) + "&body=" + Uri.encode(body)
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (t: Throwable) {
                im.manus.universalhost.HostToast.show(ctx, "Не удалось открыть браузер: $t", Toast.LENGTH_LONG)
            }
        }, 1500)
    }
}
