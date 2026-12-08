package kr.m88.brain

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import kotlin.math.max

object ImageUtil {
    /** 회전·축소 후 JPEG */
    fun jpeg(src: Bitmap, rotation: Int, maxSide: Int, quality: Int): ByteArray {
        val m = Matrix()
        val scale = maxSide.toFloat() / max(src.width, src.height)
        if (scale < 1f) m.postScale(scale, scale)
        if (rotation != 0) m.postRotate(rotation.toFloat())
        val b = if (m.isIdentity) src else Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    /** 사진 파일을 메모리에 맞게 줄여서 읽고, 찍은 방향대로 바로 세움 */
    fun load(ctx: Context, uri: Uri, maxSide: Int): Bitmap? {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val raw = cr.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val rot = runCatching {
            cr.openInputStream(uri)?.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        }.getOrDefault(0)
        val m = Matrix()
        val scale = maxSide.toFloat() / max(raw.width, raw.height)
        if (scale < 1f) m.postScale(scale, scale)
        if (rot != 0) m.postRotate(rot.toFloat())
        return if (m.isIdentity) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }
}

/** 사진 번역 화면 상태 (탭을 옮겨도 유지) */
object PhotoStore {
    data class Msg(val mine: Boolean, val text: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var image by mutableStateOf<Bitmap?>(null)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    val chat = mutableStateListOf<Msg>()
    private var contents = JSONArray()

    fun analyze(ctx: Context, uri: Uri) {
        if (busy) return
        scope.launch {
            busy = true
            error = null
            chat.clear()
            contents = JSONArray()
            try {
                val bmp = withContext(Dispatchers.IO) { ImageUtil.load(ctx, uri, 1600) }
                    ?: throw Exception("사진을 읽지 못했어요.")
                image = bmp
                val jpeg = withContext(Dispatchers.Default) { ImageUtil.jpeg(bmp, 0, 1600, 85) }
                contents.put(Gemini.userImageText(jpeg, Prefs.photoPrompt + "\n" + Defaults.SPEECH_RULE))
                val ans = Gemini.generate(contents)
                contents.put(Gemini.modelText(ans))
                chat.add(Msg(false, ans))
                if (Prefs.autoSpeak) Tts.speak(ans)
            } catch (e: Exception) {
                contents = JSONArray()
                error = e.message ?: "오류"
            } finally {
                busy = false
            }
        }
    }

    val canAsk: Boolean get() = contents.length() >= 2

    fun ask(question: String) {
        val q = question.trim()
        if (q.isEmpty() || busy || !canAsk) return
        scope.launch {
            busy = true
            error = null
            contents.put(Gemini.userText(q))
            chat.add(Msg(true, q))
            try {
                val ans = Gemini.generate(contents)
                contents.put(Gemini.modelText(ans))
                chat.add(Msg(false, ans))
                if (Prefs.autoSpeak) Tts.speak(ans)
            } catch (e: Exception) {
                contents.remove(contents.length() - 1)
                error = e.message ?: "오류"
            } finally {
                busy = false
            }
        }
    }
}
