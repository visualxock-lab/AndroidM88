package kr.m88.brain

import android.content.Context
import android.content.SharedPreferences
import android.speech.tts.TextToSpeech
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

// ---------------------------------------------------------------- 기본값

object Defaults {
    const val MODEL = "gemini-3.5-flash-lite"
    const val LIVE_MODEL = "gemini-4-live-translate"
    const val LIVE_FALLBACK = "gemini-3.5-live-translate-preview"
    const val ASSIST_MODEL = "gemini-4-live"
    const val ASSIST_FALLBACK = "gemini-3.8-live"
    const val PHOTO_PROMPT =
        "사진 속 외국어(메뉴판, 표지판, 안내문 등)를 한국어로 번역해 줘. 메뉴판이면 메뉴 이름과 가격만 알려 줘. 외국어가 없으면 사진 내용을 한두 문장으로 설명해 줘."
    const val SPEECH_RULE = "답은 소리 내어 읽어 줄 거야. 마크다운, 이모지, 표, URL 없이 자연스러운 구어체로 짧게 답해."
    const val ASSIST_INSTRUCTION =
        "너는 사용자의 눈 역할을 하는 한국어 비서야. 사용자가 카메라로 비추는 화면(초당 한 장)을 보면서 질문에 답해. 외국어 글자(메뉴판, 표지판, 안내문 등)를 물으면 한국어로 번역하고 필요한 설명을 짧게 덧붙여. 소리로 들려줄 답이니 마크다운이나 목록 없이 자연스러운 구어체로 짧게 말해."

    val LANGS = listOf("한국어" to "ko", "일본어" to "ja", "영어" to "en", "중국어" to "zh-Hans")
}

// ---------------------------------------------------------------- 설정 (폰 안에만 저장)

object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        if (!::sp.isInitialized) sp = ctx.applicationContext.getSharedPreferences("m88", Context.MODE_PRIVATE)
    }

    private fun str(key: String, def: String) = sp.getString(key, def) ?: def
    private fun put(key: String, v: String) = sp.edit().putString(key, v).apply()

    var apiKey: String
        get() = str("apiKey", "")
        set(v) = put("apiKey", v.trim())
    var model: String
        get() = str("model", Defaults.MODEL)
        set(v) = put("model", v.trim())
    var liveModel: String
        get() = str("liveModel", Defaults.LIVE_MODEL)
        set(v) = put("liveModel", v.trim())
    var cameraModel: String
        get() = str("cameraModel", Defaults.ASSIST_MODEL)
        set(v) = put("cameraModel", v.trim())
    var cameraInstruction: String
        get() = str("cameraInstruction", Defaults.ASSIST_INSTRUCTION)
        set(v) = put("cameraInstruction", v)
    var photoPrompt: String
        get() = str("photoPrompt", Defaults.PHOTO_PROMPT)
        set(v) = put("photoPrompt", v)
    var liveLang: String
        get() = str("liveLang", "ko")
        set(v) = put("liveLang", v)
    var liveToSpeaker: Boolean
        get() = sp.getBoolean("liveToSpeaker", false)
        set(v) = sp.edit().putBoolean("liveToSpeaker", v).apply()
    var cameraToSpeaker: Boolean
        get() = sp.getBoolean("cameraToSpeaker", false)
        set(v) = sp.edit().putBoolean("cameraToSpeaker", v).apply()
    var autoSpeak: Boolean
        get() = sp.getBoolean("autoSpeak", true)
        set(v) = sp.edit().putBoolean("autoSpeak", v).apply()
    var speechRate: Float
        get() = sp.getFloat("speechRate", 1.0f)
        set(v) = sp.edit().putFloat("speechRate", v).apply()
}

// ---------------------------------------------------------------- Gemini (한 번 묻고 답하기)

object Gemini {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    fun userText(text: String): JSONObject =
        JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", text)))

    fun modelText(text: String): JSONObject =
        JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", text)))

    fun userImageText(jpeg: ByteArray, text: String): JSONObject {
        val image = JSONObject().put(
            "inline_data",
            JSONObject().put("mime_type", "image/jpeg").put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
        )
        return JSONObject().put("role", "user")
            .put("parts", JSONArray().put(image).put(JSONObject().put("text", text)))
    }

    suspend fun generate(contents: JSONArray, json: Boolean = false): String = withContext(Dispatchers.IO) {
        val key = Prefs.apiKey
        if (key.isEmpty()) throw Exception("설정 탭에서 Gemini API 키를 먼저 저장하세요.")
        val model = Prefs.model.ifEmpty { Defaults.MODEL }
        val config = JSONObject().put("maxOutputTokens", 2048)
        if (json) config.put("responseMimeType", "application/json")
        val body = JSONObject().put("contents", contents).put("generationConfig", config)
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", key)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string() ?: ""
            if (!resp.isSuccessful) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                    .getOrDefault(text.take(300))
                val hint = when (resp.code) {
                    400, 403 -> " (API 키 확인)"
                    404 -> " (모델 ID 확인)"
                    429 -> " (요청 한도)"
                    else -> ""
                }
                throw Exception("HTTP ${resp.code}$hint\n$msg")
            }
            val parts = JSONObject(text).getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts")
            val out = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.getJSONObject(i)
                if (!p.optBoolean("thought", false)) out.append(p.optString("text", ""))
            }
            val result = out.toString().trim()
            if (result.isEmpty()) throw Exception("텍스트 답변이 없어요.")
            result
        }
    }
}

// ---------------------------------------------------------------- 음성 읽기

object Tts {
    private var tts: TextToSpeech? = null
    private var ready = false

    fun init(ctx: Context) {
        if (tts != null) return
        tts = TextToSpeech(ctx.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) tts?.language = Locale.KOREAN
        }
    }

    fun speak(text: String, locale: Locale = Locale.KOREAN) {
        val t = tts ?: return
        if (!ready) return
        t.language = locale
        t.setSpeechRate(Prefs.speechRate)
        t.speak(clean(text), TextToSpeech.QUEUE_FLUSH, null, "m88")
    }

    fun stop() {
        tts?.stop()
    }

    private fun clean(s: String): String =
        s.replace(Regex("https?://\\S+"), " ")
            .replace(Regex("[*_`#>|~]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
}

// ---------------------------------------------------------------- 앱 전체에서 쓰는 통역·카메라 엔진

object Hub {
    lateinit var interpret: LiveEngine
    lateinit var assistant: LiveEngine
    private var inited = false

    fun init(ctx: Context) {
        if (inited) return
        inited = true
        Prefs.init(ctx)
        Tts.init(ctx)
        interpret = LiveEngine(ctx.applicationContext, assistantMode = false)
        assistant = LiveEngine(ctx.applicationContext, assistantMode = true)
    }
}
