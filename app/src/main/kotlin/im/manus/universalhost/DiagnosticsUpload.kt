package im.manus.universalhost

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Выгрузка диагностики на GitHub: файл diagnostics/latest.txt в ветке device-logs (история версий хранится в коммитах).
 * Ветка не запускает сборку: CI слушает только main.
 *
 * Токен получает модуль GitHub (вход через браузер приложения) и кладёт в SharedPreferences "module_GitHub" (token);
 * старый токен из "module_Linux" (gh_token) тоже работает. Репозиторий публичный, поэтому отчёт виден всем;
 * чтобы оставить его приватным, укажите другой (закрытый) gh_repo в module_Linux.
 */
object DiagnosticsUpload {
    const val DEFAULT_REPO = "vladyslavbokovnia/Universal-application"
    const val BRANCH = "device-logs"
    const val PATH = "diagnostics/latest.txt"

    class Result(@JvmField val ok: Boolean, @JvmField val message: String)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("module_Linux", Context.MODE_PRIVATE)

    private fun token(ctx: Context): String {
        val a = (ctx.getSharedPreferences("module_GitHub", Context.MODE_PRIVATE).getString("token", "") ?: "").trim()
        if (a.isNotEmpty()) return a
        return (prefs(ctx).getString("gh_token", "") ?: "").trim()
    }

    private fun repo(ctx: Context): String {
        val r = (prefs(ctx).getString("gh_repo", "") ?: "").trim()
        return if (r.isEmpty()) DEFAULT_REPO else r
    }

    @JvmStatic
    fun configured(ctx: Context): Boolean = token(ctx).isNotEmpty()

    @JvmStatic
    fun upload(ctx: Context, text: String): Result {
        val token = token(ctx)
        if (token.isEmpty()) return Result(false, "вход в GitHub не выполнен (модуль GitHub)")
        val repo = repo(ctx)
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            val stamp = fmt.format(Date())
            val body = "Отправлено: $stamp\n$text"
            ensureBranch(repo, token)
            val sha = currentSha(repo, token)
            val json = JSONObject()
                .put("message", "Диагностика с телефона $stamp")
                .put("content", Base64.encodeToString(body.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                .put("branch", BRANCH)
            if (sha != null) json.put("sha", sha)
            val r = call("PUT", "https://api.github.com/repos/$repo/contents/$PATH", token, json.toString())
            if (r.first == 200 || r.first == 201) Result(true, "github.com/$repo/blob/$BRANCH/$PATH")
            else Result(false, "GitHub ответил ${r.first}: ${errorText(r.second)}")
        } catch (t: Throwable) {
            Result(false, t.toString())
        }
    }

    /** Ветки device-logs может не быть: тогда создаём её от ветки по умолчанию. */
    private fun ensureBranch(repo: String, token: String) {
        val have = call("GET", "https://api.github.com/repos/$repo/git/ref/heads/$BRANCH", token, null)
        if (have.first == 200) return
        if (have.first != 404) throw IllegalStateException("ветка ${BRANCH}: ${have.first} ${errorText(have.second)}")
        val info = call("GET", "https://api.github.com/repos/$repo", token, null)
        if (info.first != 200) throw IllegalStateException("репозиторий ${info.first}: ${errorText(info.second)}")
        val def = JSONObject(info.second).optString("default_branch", "main")
        val ref = call("GET", "https://api.github.com/repos/$repo/git/ref/heads/$def", token, null)
        if (ref.first != 200) throw IllegalStateException("ветка ${def}: ${ref.first} ${errorText(ref.second)}")
        val sha = JSONObject(ref.second).getJSONObject("object").getString("sha")
        val made = call(
            "POST", "https://api.github.com/repos/$repo/git/refs", token,
            JSONObject().put("ref", "refs/heads/$BRANCH").put("sha", sha).toString()
        )
        if (made.first != 201) throw IllegalStateException("не создать ветку: ${made.first} ${errorText(made.second)}")
    }

    private fun currentSha(repo: String, token: String): String? {
        val r = call("GET", "https://api.github.com/repos/$repo/contents/$PATH?ref=$BRANCH", token, null)
        if (r.first == 404) return null
        if (r.first != 200) throw IllegalStateException("чтение файла: ${r.first} ${errorText(r.second)}")
        return JSONObject(r.second).optString("sha", "").ifEmpty { null }
    }

    private fun errorText(body: String): String =
        try { JSONObject(body).optString("message", body.take(200)) } catch (t: Throwable) { body.take(200) }

    private fun call(method: String, url: String, token: String, body: String?): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            c.setRequestProperty("User-Agent", "UniversalHost")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val stream = if (code >= 400) c.errorStream else c.inputStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return Pair(code, text)
        } finally {
            c.disconnect()
        }
    }
}
