package im.manus.deps.voice

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import dev.omalauncher.voice.AgentLink
import dev.omalauncher.voice.LinkEvent
import dev.omalauncher.voice.Speech
import dev.omalauncher.voice.Speaker
import dev.omalauncher.voice.ParakeetModel
import dev.omalauncher.voice.SupertonicModel
import dev.omalauncher.voice.VOICE_LINKS
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.function.Consumer
import java.util.concurrent.Executors

/**
 * Voice runtime adapted from omalauncher v1.22.0.
 * AgentLink and speech engines are upstream sources; process transport is replaced by voice-relay.py.
 * All AgentLink and Android audio calls are confined to the main thread, as required by the upstream API.
 * Authentication is removed: the server listens on 127.0.0.1 only and the relay sends no HELLO line.
 */
class VoiceEngine {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "voice-attachments").apply { isDaemon = true } }
    @Volatile private var listener: Consumer<String>? = null
    @Volatile private var relay: Relay? = null
    @Volatile private var context: Context? = null
    @Volatile private var link: AgentLink? = null
    @Volatile private var agent: String? = null
    @Volatile private var resume: String? = null
    private var server: ServerSocket? = null
    private var port = 0

    // Main-thread state.
    private var speech: Speech? = null
    private var speaker: Speaker? = null
    private var language = "ru"
    private var voice: String? = null
    private var rate = 1.0f
    private val speechBuffer = StringBuilder()
    private val pendingPrompts = java.util.ArrayDeque<String>()
    private var agentReady = false
    private sealed interface PendingAttachment {
        data class Picture(val name: String, val guestPath: String, val bytes: ByteArray) : PendingAttachment
        data class Pasted(val text: String) : PendingAttachment
    }
    private val pendingAttachments = mutableListOf<PendingAttachment>()
    private var attaching = 0

    private class Relay(private val socket: Socket) {
        private val out: OutputStream = socket.getOutputStream()
        fun send(line: String) {
            try {
                synchronized(out) {
                    out.write((line + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            } catch (_: Throwable) {}
        }
        fun close() { try { socket.close() } catch (_: Throwable) {} }
    }

    @Synchronized
    fun open(app: Context, listenPort: Int, events: Consumer<String>) {
        context = app.applicationContext
        listener = events
        if (server != null && port == listenPort && server?.isClosed == false) return
        try { server?.close() } catch (_: Throwable) {}
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), listenPort))
        server = s
        port = listenPort
        Thread({ acceptLoop(s) }, "voice-accept").apply { isDaemon = true }.start()
    }

    /** Старая сигнатура с токеном: оставлена, чтобы прежний хост не падал; токен игнорируется. */
    fun open(app: Context, listenPort: Int, @Suppress("UNUSED_PARAMETER") authToken: String, events: Consumer<String>) {
        open(app, listenPort, events)
    }

    fun agents(): String = VOICE_LINKS.keys.joinToString(",")

    fun start(agentName: String, session: String?) {
        main.post {
            stopLink()
            agent = agentName
            resume = session
            launchAgent()
        }
    }

    fun prompt(text: String) {
        main.post {
            if (text.isBlank() && pendingAttachments.isEmpty() && attaching == 0) return@post
            val current = link
            if (current == null || !agentReady || attaching > 0) {
                pendingPrompts.addLast(text)
                emit(obj("waiting").put("agent", agent ?: ""))
            } else sendPrompt(text)
        }
    }

    fun cancel() { main.post { pendingPrompts.clear(); link?.cancel() } }

    fun answer(id: String, allow: Boolean, always: Boolean, instead: String?) {
        main.post {
            val current = link ?: return@post
            val handled = current.answer(id, allow, always, instead)
            if (!allow && instead != null && !handled) current.prompt(instead)
        }
    }

    fun answerQuestion(id: String, answer: String?) {
        main.post { link?.answerQuestion(id, answer) }
    }

    fun attachmentCount(): Int = pendingAttachments.size + attaching

    fun attachText(text: String) {
        main.post {
            val clean = text.trim()
            if (clean.isNotEmpty()) {
                pendingAttachments.add(PendingAttachment.Pasted(clean))
                emit(obj("attachment").put("kind", "text"))
            }
        }
    }

    fun attachImage(uri: Uri) {
        main.post {
            attaching++
            emit(obj("attachment_pending"))
        }
        io.execute {
            try {
                val bytes = compressImage(uri)
                val name = "picture-${System.nanoTime()}.jpg"
                val guestPath = "/root/.cache/omalauncher/voice-images/$name"
                main.post {
                    pendingAttachments.add(PendingAttachment.Picture(name, guestPath, bytes))
                    attaching = (attaching - 1).coerceAtLeast(0)
                    emit(obj("attachment").put("kind", "picture"))
                    flushPendingPrompts()
                }
            } catch (error: Throwable) {
                main.post {
                    attaching = (attaching - 1).coerceAtLeast(0)
                    emit(obj("attachment_error").put("message", error.message ?: error.toString()))
                    flushPendingPrompts()
                }
            }
        }
    }

    private fun compressImage(uri: Uri): ByteArray {
        val app = context ?: throw IllegalStateException("Voice ещё не инициализирован")
        val resolver = app.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = resolver.openInputStream(uri)
            ?: throw IllegalArgumentException("Не удалось открыть изображение")
        boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IllegalArgumentException("Неподдерживаемый формат изображения")
        var sample = 1
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IllegalArgumentException("Не удалось прочитать изображение")
        try {
            var quality = 85
            while (true) {
                val output = ByteArrayOutputStream()
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) {
                    throw IllegalStateException("Не удалось сжать изображение")
                }
                val data = output.toByteArray()
                if (data.size <= 2 * 1024 * 1024) return data
                if (quality <= 50) throw IllegalArgumentException("Изображение слишком большое после сжатия")
                quality -= 10
            }
        } finally {
            bitmap.recycle()
        }
    }

    /** Starts upstream Speech. The caller must request RECORD_AUDIO first. */
    /** Mirrors upstream Voice: tap to start listening, tap again to send the recognized text. */
    fun toggleListen(quietStopMs: Long) {
        main.post {
            val app = context ?: return@post
            ensureAudio()
            val s = speech ?: return@post
            if (s.listening) {
                emit(obj("speech").put("state", "stopping"))
                s.stop()
                return@post
            }
            speaker?.stop() // don't feed the agent's reply back into the microphone
            s.start(hold = true, quietStop = quietStopMs, waitStop = 30_000L) { heard ->
                if (heard.isNotBlank()) {
                    emit(obj("dictation").put("text", heard))
                    prompt(heard)
                } else emit(obj("dictation").put("text", ""))
            }
            if (s.error != null) emit(obj("error").put("message", s.error))
            else emit(obj("speech").put("state", "listening"))
        }
    }

    fun stopListening() { main.post { speech?.stop() } }
    fun cancelListening() { main.post { speech?.cancel() } }

    fun speak(text: String) { main.post { ensureAudio(); speaker?.speak(text) } }
    fun stopSpeaking() { main.post { speaker?.stop() } }

    fun useVoice(locale: String?, voiceName: String?, speechRate: Float) {
        main.post {
            language = locale?.takeIf { it.isNotBlank() } ?: "ru"
            voice = voiceName
            rate = speechRate.coerceIn(0.5f, 2.0f)
            ensureAudio()
            speaker?.use(language, voice, rate)
        }
    }

    fun speechAvailable(): Boolean = context?.let { Speech.available(it) } ?: false

    fun modelStatus(): String {
        val app = context ?: return "{}"
        val p = ParakeetModel.files
        val t = SupertonicModel.files
        return JSONObject()
            .put("parakeetDownloaded", p.downloaded(app))
            .put("parakeetDownloading", p.downloading)
            .put("parakeetBytes", p.done)
            .put("parakeetSize", p.size)
            .put("parakeetError", p.error ?: JSONObject.NULL)
            .put("supertonicDownloaded", t.downloaded(app))
            .put("supertonicDownloading", t.downloading)
            .put("supertonicBytes", t.done)
            .put("supertonicSize", t.size)
            .put("supertonicError", t.error ?: JSONObject.NULL)
            .toString()
    }

    fun enableParakeet(enabled: Boolean) {
        main.post { context?.let { ParakeetModel.files.setOn(it, enabled) } }
    }

    fun enableSupertonic(enabled: Boolean) {
        main.post { context?.let { SupertonicModel.files.setOn(it, enabled) } }
    }

    fun downloadParakeet() { main.post { context?.let { ParakeetModel.files.download(it) } } }
    fun downloadSupertonic() { main.post { context?.let { SupertonicModel.files.download(it) } } }
    fun deleteParakeet() { main.post { context?.let { ParakeetModel.files.delete(it) } } }
    fun deleteSupertonic() { main.post { context?.let { SupertonicModel.files.delete(it) } } }

    /** Called by the host fallback Activity after ACTION_RECOGNIZE_SPEECH. */
    fun spoken(heard: String?) { Speech.spoken(heard) }

    fun status(): String =
        "порт ${if (port == 0) "закрыт" else port}, relay ${if (relay != null) "на связи" else "нет"}, агент ${agent ?: "не выбран"}"

    fun close() {
        synchronized(this) {
            try { server?.close() } catch (_: Throwable) {}
            server = null
            port = 0
        }
        relay?.close()
        relay = null
        main.post {
            stopLink()
            speech?.cancel()
            speech = null
            speaker?.stop()
            speaker = null
            agent = null
            resume = null
            pendingAttachments.clear()
            attaching = 0
            listener = null
        }
    }

    private fun ensureAudio() {
        val app = context ?: return
        if (speaker == null) {
            speaker = Speaker(app).also {
                it.use(language, voice, rate)
                it.warmUp()
            }
        }
        if (speech == null) speech = Speech(app) { speaker?.locale ?: Locale.forLanguageTag(language) }
    }

    private fun acceptLoop(s: ServerSocket) {
        while (!s.isClosed) {
            val client = try { s.accept() } catch (_: Throwable) { break }
            Thread({ serve(client) }, "voice-relay-client").apply { isDaemon = true }.start()
        }
    }

    private fun serve(client: Socket) {
        val connection = Relay(client)
        try {
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            // Без токена: relay считается подключённым сразу после соединения.
            relay?.close()
            relay = connection
            main.post {
                emit(obj("relay").put("state", "connected"))
                main.postDelayed({ if (link == null) launchAgent() }, 800L)
            }
            while (true) {
                val line = reader.readLine() ?: break
                when {
                    line.startsWith("O ") -> {
                        val payload = line.substring(2)
                        main.post { link?.read(payload)?.forEach(::handleEvent) }
                    }
                    line.startsWith("E ") -> main.post { emit(obj("stderr").put("line", line.substring(2))) }
                    line.startsWith("A ") -> main.post { emit(obj("default_agent").put("name", line.substring(2).trim())) }
                    line.startsWith("X ") -> {
                        val code = line.substring(2).trim()
                        main.post { onExit(code) }
                    }
                    // Строки "HELLO ..." от старого relay игнорируются.
                }
            }
        } catch (e: Throwable) {
            android.util.Log.e("VoiceEngine", "serve() exception", e)
        } finally {
            connection.close()
            if (relay === connection) {
                relay = null
                main.post { link = null; agentReady = false; emit(obj("relay").put("state", "lost")) }
            }
        }
    }

    private fun launchAgent() {
        try {
            val name = agent ?: return
            val factory = VOICE_LINKS[name]
            if (factory == null) {
                emit(obj("error").put("message", "неизвестный агент: $name"))
                return
            }
            val connection = relay
            if (connection == null) {
                emit(obj("waiting").put("agent", name))
                return
            }
            val current = factory { line -> relay?.send("I $line") }
            link = current
            agentReady = false
            speechBuffer.setLength(0)
            connection.send("P $name")
            connection.send("EXEC " + Base64.encodeToString(current.command(resume).toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            current.open(resume).forEach(::handleEvent)
            emit(obj("started").put("agent", name))
        } catch (error: Throwable) {
            link = null
            emit(obj("error").put("message", error.message ?: error.toString()))
        }
    }
    private fun stopLink() {
        if (link != null) try { relay?.send("KILL") } catch (_: Throwable) {}
        link = null
        agentReady = false
        speechBuffer.setLength(0)
        pendingPrompts.clear()
        speaker?.stop()
    }

    private fun onExit(code: String) {
        flushSpeech()
        link = null
        agentReady = false
        emit(obj("exit").put("code", code))
    }

    private fun flushPendingPrompts() {
        if (!agentReady || link == null || attaching > 0) return
        while (pendingPrompts.isNotEmpty()) {
            val queued = pendingPrompts.removeFirst()
            if (queued.isNotBlank() || pendingAttachments.isNotEmpty()) sendPrompt(queued)
        }
    }

    private fun sendPrompt(text: String) {
        val current = link ?: return
        val parts = pendingAttachments.toList()
        pendingAttachments.clear()
        val lines = ArrayList<String>()
        for (part in parts) {
            when (part) {
                is PendingAttachment.Picture -> {
                    val encoded = Base64.encodeToString(part.bytes, Base64.NO_WRAP)
                    relay?.send("FILE ${part.name} $encoded")
                    lines.add("[The user attached a picture: ${part.guestPath} — look at it.]")
                }
                is PendingAttachment.Pasted -> {
                    val longest = Regex("`+").findAll(part.text).maxOfOrNull { it.value.length } ?: 0
                    val fence = "`".repeat(maxOf(3, longest + 1))
                    lines.add("[The user pasted this:]\n$fence\n${part.text}\n$fence")
                }
            }
        }
        if (text.isNotBlank()) lines.add(text)
        current.prompt(lines.joinToString("\n\n"))
    }

    private fun handleEvent(event: LinkEvent) {
        if (event == LinkEvent.ResumeFailed) resume = null
        if (event == LinkEvent.Ready) {
            agentReady = true
            flushPendingPrompts()
        }
        when (event) {
            is LinkEvent.Text -> {
                queueSpeech(event.text)
                emitEvent(event)
            }
            is LinkEvent.Done -> {
                flushSpeech()
                emitEvent(event)
            }
            else -> emitEvent(event)
        }
    }

    private fun queueSpeech(text: String) {
        speechBuffer.append(text)
        while (true) {
            val match = Regex("(?<=[.!?。！？])\\s+|\\n+").find(speechBuffer) ?: break
            val sentence = speechBuffer.substring(0, match.range.first).trim()
            speechBuffer.delete(0, match.range.last + 1)
            val clean = spokenText(sentence)
            if (clean.isNotEmpty()) { ensureAudio(); speaker?.speak(clean) }
        }
    }

    private fun spokenText(value: String): String =
        value
            .replace(Regex("```.*?```", RegexOption.DOT_MATCHES_ALL), " ")
            .replace(Regex("\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
            .replace(Regex("https?://\\S+"), "a link")
            .replace(Regex("[*_#`>|~]"), "")
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .joinToString(" ")

    private fun flushSpeech() {
        val last = speechBuffer.toString().trim()
        speechBuffer.setLength(0)
        val clean = spokenText(last)
        if (clean.isNotEmpty()) { ensureAudio(); speaker?.speak(clean) }
    }

    private fun obj(type: String) = JSONObject().put("t", type)
    private fun emit(value: JSONObject) {
        try { listener?.accept(value.toString()) } catch (_: Throwable) {}
    }

    private fun emitEvent(event: LinkEvent) {
        val out = when (event) {
            is LinkEvent.Session -> obj("session").put("id", event.id)
            LinkEvent.Ready -> obj("ready")
            LinkEvent.ResumeFailed -> obj("resume_failed")
            is LinkEvent.Text -> obj("text").put("text", event.text)
            LinkEvent.Thinking -> obj("thinking")
            LinkEvent.Working -> obj("working")
            is LinkEvent.Step -> obj("step").put("verb", event.act.verb.name).put("what", event.act.what).put("images", JSONArray(event.images)).put("sub", event.sub)
            is LinkEvent.Ask -> obj("ask").put("id", event.id).put("verb", event.act.verb.name).put("what", event.act.what).put("detail", event.detail).put("key", event.key)
            is LinkEvent.Question -> obj("question").put("id", event.id).put("question", event.question).put("choices", JSONArray(event.choices))
            is LinkEvent.Done -> obj("done").put("error", event.error ?: JSONObject.NULL).put("cancelled", event.cancelled)
            is LinkEvent.Retrying -> obj("retrying").put("error", event.error)
            is LinkEvent.Failed -> obj("failed").put("message", event.message)
        }
        emit(out)
    }
}
