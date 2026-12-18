package im.manus.deps.voice

import android.content.Context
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
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Executors
import java.util.function.Consumer

/**
 * Voice runtime adapted from omalauncher v1.22.0.
 * AgentLink and the speech engines are upstream sources; only process transport is replaced by voice-relay.py.
 */
class VoiceEngine {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "voice-agent").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var listener: Consumer<String>? = null
    @Volatile private var token = ""
    @Volatile private var relay: Relay? = null
    private var server: ServerSocket? = null
    private var port = 0
    private var context: Context? = null

    // Worker-thread state: AgentLink is deliberately confined to one thread.
    @Volatile private var link: AgentLink? = null
    private var agent: String? = null
    private var resume: String? = null
    private val speechBuffer = StringBuilder()

    // Main-thread state: Android audio APIs and upstream Speech/Speaker.
    private var speech: Speech? = null
    private var speaker: Speaker? = null
    private var language = "ru"
    private var voice: String? = null
    private var rate = 1.0f

    private class Relay(private val socket: Socket) {
        private val out: OutputStream = socket.getOutputStream()
        fun send(line: String) {
            synchronized(out) {
                out.write((line + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
        fun close() { try { socket.close() } catch (_: Throwable) {} }
    }

    @Synchronized
    fun open(app: Context, listenPort: Int, authToken: String, events: Consumer<String>) {
        context = app.applicationContext
        token = authToken
        listener = events
        if (server != null && port == listenPort) return
        server?.close()
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), listenPort))
        server = s
        port = listenPort
        Thread({ acceptLoop(s) }, "voice-accept").apply { isDaemon = true }.start()
    }

    fun agents(): String = VOICE_LINKS.keys.joinToString(",")

    fun start(agentName: String, session: String?) = post {
        stopLink()
        agent = agentName
        resume = session
        launchAgent()
    }

    fun prompt(text: String) = post {
        val current = link
        if (current == null) emit(obj("error").put("message", "агент ещё не подключён"))
        else current.prompt(text)
    }

    fun cancel() = post { link?.cancel() }

    fun answer(id: String, allow: Boolean, always: Boolean, instead: String?) = post {
        val current = link ?: return@post
        val handled = current.answer(id, allow, always, instead)
        if (!allow && instead != null && !handled) current.prompt(instead)
    }

    fun answerQuestion(id: String, answer: String?) = post { link?.answerQuestion(id, answer) }

    /** Starts upstream Speech. The caller must request RECORD_AUDIO first. */
    fun listen(quietStopMs: Long) {
        main.post {
            val app = context ?: return@post
            ensureAudio()
            speaker?.stop() // never feed the agent's reply back into the microphone
            val s = speech ?: return@post
            s.start(hold = true, quietStop = quietStopMs, waitStop = quietStopMs) { heard ->
                if (heard.isNotBlank()) {
                    emit(obj("dictation").put("text", heard))
                    prompt(heard)
                } else {
                    emit(obj("dictation").put("text", ""))
                }
            }
            emit(obj("speech").put("state", "listening"))
        }
    }

    fun stopListening() { main.post { speech?.stop() } }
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
            server?.close()
            server = null
            port = 0
        }
        main.post {
            speech?.cancel()
            speech = null
            speaker?.stop()
            speaker = null
        }
        post {
            stopLink()
            agent = null
        }
        relay?.close()
        relay = null
        listener = null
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
            if (reader.readLine() != "HELLO $token") return
            relay?.close()
            relay = connection
            post { emit(obj("relay").put("state", "connected")); launchAgent() }
            while (true) {
                val line = reader.readLine() ?: break
                when {
                    line.startsWith("O ") -> {
                        val payload = line.substring(2)
                        main.post { link?.read(payload)?.forEach(::handleEvent) }
                    }
                    line.startsWith("E ") -> post { emit(obj("stderr").put("line", line.substring(2))) }
                    line.startsWith("X ") -> post { onExit(line.substring(2).trim()) }
                }
            }
        } catch (_: Throwable) {
        } finally {
            connection.close()
            if (relay === connection) {
                relay = null
                post { link = null; emit(obj("relay").put("state", "lost")) }
            }
        }
    }

    private fun launchAgent() {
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
        main.post { speechBuffer.setLength(0) }
        connection.send("EXEC " + Base64.encodeToString(current.command(resume).toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        emit(obj("started").put("agent", name))
        current.open(resume).forEach { event -> main.post { handleEvent(event) } }
    }

    private fun stopLink() {
        if (link != null) try { relay?.send("KILL") } catch (_: Throwable) {}
        link = null
        main.post { speechBuffer.setLength(0); speaker?.stop() }
    }

    private fun onExit(code: String) {
        link = null
        main.post {
            flushSpeech()
            emit(obj("exit").put("code", code))
        }
    }

    private fun handleEvent(event: LinkEvent) {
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
            if (sentence.isNotEmpty()) main.post { ensureAudio(); speaker?.speak(sentence) }
        }
    }

    private fun flushSpeech() {
        val last = speechBuffer.toString().trim()
        speechBuffer.setLength(0)
        if (last.isNotEmpty()) main.post { ensureAudio(); speaker?.speak(last) }
    }

    private fun post(block: () -> Unit) {
        worker.execute {
            try { block() } catch (e: Throwable) {
                emit(obj("error").put("message", e.message ?: e.toString()))
            }
        }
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
