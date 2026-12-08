package kr.m88.brain

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Gemini Live 연결.
 * - 통역 모드: 마이크 → Live Translate → 번역 음성
 * - 카메라 모드(assistantMode): 마이크 + 카메라 화면(초당 1장) → Gemini Live → 답 음성
 * 메시지 형식은 공식 google-genai SDK가 보내는 것과 같음.
 */
class LiveEngine(private val ctx: Context, private val assistantMode: Boolean) {
    data class Line(val source: String, val target: String)

    val running = MutableStateFlow(false)
    val paused = MutableStateFlow(false)
    val status = MutableStateFlow("대기 중")
    val stats = MutableStateFlow("")
    val level = MutableStateFlow(0f)
    val curSource = MutableStateFlow("")
    val curTarget = MutableStateFlow("")
    val history = MutableStateFlow<List<Line>>(emptyList())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var micJob: Job? = null
    private var playJob: Job? = null
    private var playQueue = Channel<ByteArray>(Channel.UNLIMITED)
    private var ws: WebSocket? = null
    private val ready = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val lostHandled = AtomicInteger(-1)

    private var model = ""
    private var lang = "ko"
    private var instruction = ""
    private var toSpeaker = false
    private var failures = 0
    private var focus: AudioFocusRequest? = null
    private var aec: AcousticEchoCanceler? = null
    @Volatile private var lastVoiceAt = 0L

    fun isReady(): Boolean = ready.get()
    private var sentBytes = 0L
    private var recvBytes = 0L

    private val endpoint =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

    // ------------------------------------------------------------ 시작·중지

    /** 실패하면 이유를 돌려줌 */
    fun start(model: String, lang: String, instruction: String, toSpeaker: Boolean): String? {
        if (running.value) return null
        if (Prefs.apiKey.isEmpty()) return "설정 탭에서 Gemini API 키를 먼저 저장하세요."
        val def = if (assistantMode) Defaults.ASSIST_MODEL else Defaults.LIVE_MODEL
        this.model = model.trim().ifEmpty { def }
        this.lang = lang
        this.instruction = instruction.ifBlank { Defaults.ASSIST_INSTRUCTION }
        this.toSpeaker = toSpeaker
        val err = startAudio()
        if (err != null) {
            stopAudio()
            return err
        }
        failures = 0
        sentBytes = 0
        recvBytes = 0
        paused.value = false
        running.value = true
        history.value = emptyList()
        connect()
        return null
    }

    fun stop() {
        if (!running.value) return
        running.value = false
        paused.value = false
        generation.incrementAndGet()
        ready.set(false)
        ws?.close(1000, null)
        ws = null
        stopAudio()
        flush()
        status.value = "중지했어요"
        stats.value = ""
        level.value = 0f
    }

    /** 이어폰 탭 등: 마이크는 켜 둔 채 Gemini 연결만 끊었다 다시 붙임 */
    fun togglePause() {
        if (!running.value) return
        if (paused.value) {
            paused.value = false
            failures = 0
            connect()
        } else {
            paused.value = true
            generation.incrementAndGet()
            ready.set(false)
            ws?.close(1000, null)
            ws = null
            clearPlayback()
            flush()
            status.value = "일시정지 · 이어폰 탭이나 재개 버튼으로 다시 시작"
        }
    }

    // ------------------------------------------------------------ 오디오

    @SuppressLint("MissingPermission")
    private fun startAudio(): String? {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val source = if (toSpeaker) MediaRecorder.AudioSource.VOICE_COMMUNICATION
        else MediaRecorder.AudioSource.VOICE_RECOGNITION
        val inMin = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(source, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(inMin, 6400))
        } catch (e: Exception) {
            return "마이크를 열지 못했어요: ${e.message}"
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return "마이크를 열지 못했어요 (권한을 확인하세요)"
        }
        // 기기 마이크를 우선 (블루투스 이어폰 마이크는 통화 모드라 음질이 낮음)
        am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            ?.let { rec.setPreferredDevice(it) }

        val outMin = AudioTrack.getMinBufferSize(24000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val usage = AudioAttributes.USAGE_MEDIA
        val trk = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(24000)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(outMin, 9600))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (toSpeaker) {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                ?.let { trk.setPreferredDevice(it) }
        }

        if (source == MediaRecorder.AudioSource.VOICE_COMMUNICATION && AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(rec.audioSessionId)?.apply { setEnabled(true) } }.getOrNull()
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { }
            .build()
            .also { am.requestAudioFocus(it) }

        record = rec
        track = trk
        playQueue = Channel(Channel.UNLIMITED)
        rec.startRecording()
        trk.play()

        // 마이크: 100ms씩 읽어서 연결돼 있으면 보냄
        micJob = scope.launch(Dispatchers.IO) {
            val buf = ShortArray(1600)
            while (isActive) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) sum += buf[i].toDouble() * buf[i]
                level.value = min(1f, (sqrt(sum / n) / 4000.0).toFloat())
                if (ready.get()) {
                    val bytes = ByteArray(n * 2)
                    // 스피커로 내보낼 때는 답이 나오는 동안 마이크를 무음으로 (자기 목소리를 다시 듣지 않게)
                    val gated = toSpeaker && SystemClock.elapsedRealtime() - lastVoiceAt < 500
                    if (!gated) for (i in 0 until n) {
                        bytes[2 * i] = (buf[i].toInt() and 0xff).toByte()
                        bytes[2 * i + 1] = (buf[i].toInt() shr 8 and 0xff).toByte()
                    }
                    sendAudio(bytes)
                }
            }
        }

        // 재생: 받은 음성을 순서대로. 없으면 짧은 무음을 써서 '재생 중' 상태 유지 (이어폰 탭 신호 받기용)
        val silence = ByteArray(960)
        val q = playQueue
        playJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val got = withTimeoutOrNull(20) { q.receive() }
                val chunk = got ?: silence
                try {
                    trk.write(chunk, 0, chunk.size)
                    if (got != null) lastVoiceAt = SystemClock.elapsedRealtime()
                } catch (e: Exception) {
                    break
                }
            }
        }
        return null
    }

    private fun stopAudio() {
        val jobs = listOfNotNull(micJob, playJob)
        jobs.forEach { it.cancel() }
        micJob = null
        playJob = null
        // 읽기·쓰기가 멈춘 뒤에 해제 (도중에 해제하면 튕길 수 있음)
        runCatching { record?.stop() }
        runCatching { track?.pause(); track?.flush() }
        runBlocking { withTimeoutOrNull(500) { jobs.forEach { it.join() } } }
        aec?.release()
        aec = null
        focus?.let { f ->
            (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(f)
        }
        focus = null
        runCatching { record?.stop() }
        runCatching { record?.release() }
        runCatching { track?.stop() }
        runCatching { track?.release() }
        record = null
        track = null
    }

    private fun clearPlayback() {
        while (playQueue.tryReceive().isSuccess) { /* 비우기 */ }
        runCatching {
            track?.pause()
            track?.flush()
            track?.play()
        }
    }

    // ------------------------------------------------------------ Gemini Live 연결

    private fun connect() {
        val gen = generation.incrementAndGet()
        ready.set(false)
        status.value = "연결 중... ($model)"
        val req = Request.Builder().url(endpoint).header("x-goog-api-key", Prefs.apiKey).build()
        ws = Gemini.http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(setupMessage().toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handle(text, gen)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handle(bytes.utf8(), gen)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                connectionLost(gen, "$code $reason")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                connectionLost(gen, t.message ?: "연결 오류")
            }
        })
    }

    private fun setupMessage(): JSONObject {
        val setup = JSONObject()
            .put("model", "models/$model")
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
        if (assistantMode) {
            setup.put(
                "generationConfig", JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put("speechConfig", JSONObject().put("language_code", "ko-KR"))
            )
            setup.put(
                "systemInstruction", JSONObject()
                    .put("parts", JSONArray().put(JSONObject().put("text", instruction)))
                    .put("role", "user")
            )
        } else {
            setup.put(
                "generationConfig", JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "translationConfig", JSONObject()
                            .put("targetLanguageCode", lang)
                            .put("echoTargetLanguage", false)
                    )
            )
        }
        return JSONObject().put("setup", setup)
    }

    private fun sendAudio(pcm: ByteArray) {
        val msg = JSONObject().put(
            "realtime_input", JSONObject().put(
                "audio", JSONObject()
                    .put("data", Base64.encodeToString(pcm, Base64.NO_WRAP))
                    .put("mime_type", "audio/pcm;rate=16000")
            )
        )
        if (ws?.send(msg.toString()) == true) {
            sentBytes += pcm.size
            updateStats()
        }
    }

    /** 카메라 화면 한 장 (초당 1장 정도) */
    fun sendVideoFrame(jpeg: ByteArray) {
        if (!ready.get()) return
        val msg = JSONObject().put(
            "realtime_input", JSONObject().put(
                "video", JSONObject()
                    .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                    .put("mime_type", "image/jpeg")
            )
        )
        ws?.send(msg.toString())
    }

    private var lastStats = 0L
    private fun updateStats() {
        val now = System.currentTimeMillis()
        if (now - lastStats < 1000) return
        lastStats = now
        stats.value = "보낸 소리 ${sentBytes / 32000}초 · 받은 음성 ${recvBytes / 48000}초"
    }

    private fun handle(text: String, gen: Int) {
        if (gen != generation.get()) return
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (obj.has("setupComplete")) {
            ready.set(true)
            failures = 0
            status.value = (if (assistantMode) "보는 중 · " else "통역 중 · ") + model
            return
        }
        if (obj.has("goAway")) status.value = "서버가 곧 연결을 끊어요. 자동으로 다시 연결합니다..."
        val sc = obj.optJSONObject("serverContent") ?: return

        if (sc.optBoolean("interrupted", false)) clearPlayback()

        sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
            for (i in 0 until parts.length()) {
                val data = parts.getJSONObject(i).optJSONObject("inlineData")?.optString("data", "") ?: ""
                if (data.isNotEmpty()) {
                    val pcm = Base64.decode(data, Base64.DEFAULT)
                    recvBytes += pcm.size
                    playQueue.trySend(pcm)
                }
            }
        }
        sc.optJSONObject("inputTranscription")?.optString("text", "")?.let {
            if (it.isNotEmpty()) curSource.value = curSource.value + it
        }
        sc.optJSONObject("outputTranscription")?.optString("text", "")?.let {
            if (it.isNotEmpty()) {
                curTarget.value = curTarget.value + it
                val s = curTarget.value.trim()
                if (s.length > 300 || (s.length > 50 && s.last() in ".?!。？！")) flush()
            }
        }
        if (sc.optBoolean("turnComplete", false)) flush()
    }

    private fun connectionLost(gen: Int, reason: String) {
        if (gen != generation.get() || !running.value || paused.value) return
        if (lostHandled.getAndSet(gen) == gen) return   // 같은 연결의 중복 알림은 한 번만
        ready.set(false)
        val low = reason.lowercase()
        if (low.contains("api key") || low.contains("api_key") || low.contains("permission") || low.contains("unauthenticated")) {
            stop()
            status.value = "API 키 문제로 연결하지 못했어요.\n${reason.take(200)}"
            return
        }
        val (primary, fallback) = if (assistantMode) Defaults.ASSIST_MODEL to Defaults.ASSIST_FALLBACK
        else Defaults.LIVE_MODEL to Defaults.LIVE_FALLBACK
        if (model == primary && (low.contains("not found") || low.contains("not supported") || low.contains("unknown model"))) {
            model = fallback
            status.value = "모델을 바꿔 다시 연결해요 ($model)"
            connect()
            return
        }
        failures += 1
        if (failures >= 5) {
            stop()
            status.value = "연결이 계속 끊겨요.\n${reason.take(200)}"
            return
        }
        status.value = "연결이 끊겨 다시 연결해요... ($failures/5)"
        scope.launch {
            delay(min(2000L * failures, 8000L))
            if (running.value && !paused.value && gen == generation.get()) connect()
        }
    }

    private fun flush() {
        val s = curSource.value.trim()
        val t = curTarget.value.trim()
        if (s.isNotEmpty() || t.isNotEmpty()) {
            history.value = (listOf(Line(s, t)) + history.value).take(100)
        }
        curSource.value = ""
        curTarget.value = ""
    }
}
