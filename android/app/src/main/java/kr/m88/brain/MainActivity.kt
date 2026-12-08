@file:OptIn(ExperimentalMaterial3Api::class)

package kr.m88.brain

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Hub.init(this)
        enableEdgeToEdge()
        setContent { AppTheme { App() } }
    }
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    val dark = isSystemInDarkTheme()
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun App() {
    var tab by rememberSaveable { mutableIntStateOf(if (Prefs.apiKey.isEmpty()) 3 else 0) }
    val tabs = listOf(
        "통역" to Icons.Filled.Translate,
        "카메라 라이브" to Icons.Filled.Videocam,
        "사진 번역" to Icons.Filled.Photo,
        "설정" to Icons.Filled.Settings,
    )
    Scaffold(
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(icon, contentDescription = null) },
                        label = { Text(label) },
                    )
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> InterpretScreen()
                1 -> CameraScreen()
                2 -> PhotoScreen()
                else -> SettingsScreen()
            }
        }
    }
}

// ---------------------------------------------------------------- 공통

fun granted(ctx: Context, perm: String) =
    ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

fun toast(ctx: Context, msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()

/** 권한이 있으면 바로, 없으면 물어본 뒤 action 실행 */
@Composable
fun rememberPermissionRunner(): (List<String>, String, () -> Unit) -> Unit {
    val ctx = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var required by remember { mutableStateOf<List<String>>(emptyList()) }
    var deniedMsg by remember { mutableStateOf("") }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (required.all { p -> granted(ctx, p) }) pending?.invoke() else toast(ctx, deniedMsg)
        pending = null
    }
    return { perms, msg, action ->
        if (perms.all { granted(ctx, it) }) {
            action()
        } else {
            required = perms
            deniedMsg = msg
            pending = action
            val ask = perms.toMutableList()
            if (Build.VERSION.SDK_INT >= 33) ask += Manifest.permission.POST_NOTIFICATIONS
            launcher.launch(ask.toTypedArray())
        }
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
}

@Composable
fun LangChips(selected: String, enabled: Boolean, onSelect: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Defaults.LANGS.forEach { (name, code) ->
            FilterChip(
                selected = selected == code,
                onClick = { onSelect(code) },
                enabled = enabled,
                label = { Text(name) },
            )
        }
    }
}

@Composable
fun SwitchRow(text: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
fun LineCard(source: String, target: String, live: Boolean = false) {
    Card(
        Modifier.fillMaxWidth(),
        colors = if (live) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
        else CardDefaults.cardColors(),
    ) {
        Column(Modifier.padding(12.dp)) {
            if (source.isNotBlank()) {
                Text(source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (target.isNotBlank()) {
                Text(target, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// ---------------------------------------------------------------- 통역

@Composable
fun InterpretScreen() {
    val ctx = LocalContext.current
    val e = Hub.interpret
    val running by e.running.collectAsState()
    val paused by e.paused.collectAsState()
    val status by e.status.collectAsState()
    val stats by e.stats.collectAsState()
    val level by e.level.collectAsState()
    val src by e.curSource.collectAsState()
    val tgt by e.curTarget.collectAsState()
    val history by e.history.collectAsState()
    var lang by remember { mutableStateOf(Prefs.liveLang) }
    var speaker by remember { mutableStateOf(Prefs.liveToSpeaker) }
    var error by remember { mutableStateOf<String?>(null) }
    val perm = rememberPermissionRunner()

    LazyColumn(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Spacer(Modifier.size(8.dp))
            SectionTitle("실시간 통역")
            Text(
                "들리는 말을 아래 언어로 바꿔서 이어폰으로 들려줘요. 일본어·영어·중국어 → 한국어는 '한국어', 내 말을 상대 언어로 바꾸려면 그 언어를 고르세요.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            LangChips(lang, enabled = !running) {
                lang = it
                Prefs.liveLang = it
            }
        }
        item {
            SwitchRow("번역 음성을 폰 스피커로 (상대방에게 들려주기)", speaker, enabled = !running) {
                speaker = it
                Prefs.liveToSpeaker = it
            }
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!running) {
                    Button(
                        onClick = {
                            perm(listOf(Manifest.permission.RECORD_AUDIO), "마이크 권한이 있어야 통역할 수 있어요.") {
                                val err = e.start(Prefs.liveModel, lang, "", speaker)
                                error = err
                                if (err == null) LiveService.start(ctx)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("통역 시작") }
                } else {
                    Button(onClick = { e.togglePause() }, modifier = Modifier.weight(1f)) {
                        Text(if (paused) "재개" else "일시정지")
                    }
                    OutlinedButton(
                        onClick = {
                            e.stop()
                            LiveService.stop(ctx)
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("중지") }
                }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(status, style = MaterialTheme.typography.bodyMedium)
                if (running) {
                    LinearProgressIndicator(progress = { level }, modifier = Modifier.fillMaxWidth())
                    if (stats.isNotEmpty()) {
                        Text(stats, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (!running) {
                    Text(
                        "통역 중에는 화면을 꺼도 계속 돼요. 이어폰을 탭(재생/일시정지)하면 일시정지·재개.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (src.isNotBlank() || tgt.isNotBlank()) {
            item { LineCard(src, tgt, live = true) }
        }
        items(history) { LineCard(it.source, it.target) }
        item { Spacer(Modifier.size(16.dp)) }
    }
}

// ---------------------------------------------------------------- 카메라 라이브

@Composable
fun CameraScreen() {
    val ctx = LocalContext.current
    val activity = ctx as ComponentActivity
    val e = Hub.assistant
    val running by e.running.collectAsState()
    val status by e.status.collectAsState()
    val level by e.level.collectAsState()
    val src by e.curSource.collectAsState()
    val tgt by e.curTarget.collectAsState()
    val history by e.history.collectAsState()
    var speaker by remember { mutableStateOf(Prefs.cameraToSpeaker) }
    var error by remember { mutableStateOf<String?>(null) }
    var hasCam by remember { mutableStateOf(granted(ctx, Manifest.permission.CAMERA)) }
    val camAsk = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { hasCam = it }
    val perm = rememberPermissionRunner()

    LaunchedEffect(Unit) { if (!hasCam) camAsk.launch(Manifest.permission.CAMERA) }
    DisposableEffect(Unit) {
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            e.stop()   // 탭을 떠나면 종료
        }
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(1f).background(Color.Black)) {
            if (hasCam) {
                CameraPreview { jpeg -> e.sendVideoFrame(jpeg) }
            } else {
                TextButton(onClick = { camAsk.launch(Manifest.permission.CAMERA) }, modifier = Modifier.align(Alignment.Center)) {
                    Text("카메라 권한 허용하기", color = Color.White)
                }
            }
            val shown = if (src.isBlank() && tgt.isBlank()) history.firstOrNull() else LiveEngine.Line(src, tgt)
            if (shown != null) {
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.6f)).padding(12.dp)
                ) {
                    if (shown.source.isNotBlank()) Text("🗣 ${shown.source}", color = Color.White.copy(alpha = 0.75f), fontSize = 13.sp)
                    if (shown.target.isNotBlank()) Text(shown.target, color = Color.White, fontSize = 17.sp)
                }
            }
        }
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(status, style = MaterialTheme.typography.bodySmall)
            if (running) LinearProgressIndicator(progress = { level }, modifier = Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            SwitchRow("답을 폰 스피커로 (이어폰 없을 때)", speaker, enabled = !running) {
                speaker = it
                Prefs.cameraToSpeaker = it
            }
            if (!running) {
                Button(
                    onClick = {
                        perm(listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA), "마이크·카메라 권한이 필요해요.") {
                            hasCam = true
                            // 마이크는 한 곳만 쓸 수 있어서 통역이 켜져 있으면 끔
                            if (Hub.interpret.running.value) {
                                Hub.interpret.stop()
                                LiveService.stop(ctx)
                            }
                            error = e.start(Prefs.cameraModel, "ko", Prefs.cameraInstruction, speaker)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("라이브 시작 · 비추면서 말로 물어보세요") }
            } else {
                OutlinedButton(onClick = { e.stop() }, modifier = Modifier.fillMaxWidth()) { Text("라이브 중지") }
            }
        }
    }
}

@Composable
fun CameraPreview(onFrame: (ByteArray) -> Unit) {
    val ctx = LocalContext.current
    val owner = ctx as ComponentActivity
    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    val frame by rememberUpdatedState(onFrame)

    DisposableEffect(Unit) {
        val exec = Executors.newSingleThreadExecutor()
        val future = ProcessCameraProvider.getInstance(ctx)
        var provider: ProcessCameraProvider? = null
        var disposed = false
        future.addListener({
            if (disposed) return@addListener
            val p = future.get()
            provider = p
            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(previewView.surfaceProvider)
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            var last = 0L
            analysis.setAnalyzer(exec) { img ->
                try {
                    val now = SystemClock.elapsedRealtime()
                    if (now - last >= 1000 && Hub.assistant.isReady()) {
                        last = now
                        val jpeg = ImageUtil.jpeg(img.toBitmap(), img.imageInfo.rotationDegrees, 768, 70)
                        frame(jpeg)
                    }
                } catch (_: Exception) {
                } finally {
                    img.close()
                }
            }
            try {
                p.unbindAll()
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (ex: Exception) {
                toast(ctx, "카메라를 열지 못했어요: ${ex.message}")
            }
        }, ContextCompat.getMainExecutor(ctx))
        onDispose {
            disposed = true
            provider?.unbindAll()
            exec.shutdown()
        }
    }
    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
}

// ---------------------------------------------------------------- 사진 번역

@Composable
fun PhotoScreen() {
    val ctx = LocalContext.current
    val perm = rememberPermissionRunner()
    var question by remember { mutableStateOf("") }

    fun shotUri(): Uri {
        val dir = File(ctx.cacheDir, "photos").apply { mkdirs() }
        return FileProvider.getUriForFile(ctx, "kr.m88.brain.files", File(dir, "shot.jpg"))
    }

    val take = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) PhotoStore.analyze(ctx, shotUri())
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) PhotoStore.analyze(ctx, uri)
    }

    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SectionTitle("사진 번역")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    perm(listOf(Manifest.permission.CAMERA), "카메라 권한이 필요해요.") { take.launch(shotUri()) }
                },
                enabled = !PhotoStore.busy,
                modifier = Modifier.weight(1f),
            ) { Text("사진 찍기") }
            OutlinedButton(
                onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                enabled = !PhotoStore.busy,
                modifier = Modifier.weight(1f),
            ) { Text("앨범에서") }
        }

        PhotoStore.image?.let {
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
            )
        }

        PhotoStore.chat.forEach { m ->
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = if (m.mine) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                else CardDefaults.cardColors(),
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text(if (m.mine) "나" else "Gemini", style = MaterialTheme.typography.labelSmall)
                    Text(m.text, style = MaterialTheme.typography.bodyLarge)
                    if (!m.mine) {
                        TextButton(onClick = { Tts.speak(m.text) }) { Text("🔊 읽어 주기") }
                    }
                }
            }
        }

        if (PhotoStore.busy) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text("Gemini가 보는 중...")
            }
        }
        PhotoStore.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }

        if (PhotoStore.canAsk) {
            HorizontalDivider()
            Text("이 사진에 대해 이어서 질문하기", style = MaterialTheme.typography.labelLarge)
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("추천 메뉴는?", "가장 싼 건?", "맵거나 알레르기 주의할 거 있어?", "더 자세히 설명해 줘", "주문할 때 뭐라고 말해?").forEach { q ->
                    AssistChip(onClick = { PhotoStore.ask(q) }, label = { Text(q) }, enabled = !PhotoStore.busy)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("예: 이 중에 돼지고기 없는 거?") },
                    singleLine = true,
                )
                IconButton(
                    onClick = {
                        PhotoStore.ask(question)
                        question = ""
                    },
                    enabled = !PhotoStore.busy && question.isNotBlank(),
                ) { Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "보내기") }
            }
        }
    }
}

// ---------------------------------------------------------------- 설정

@Composable
fun SettingsScreen() {
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var key by remember { mutableStateOf(Prefs.apiKey) }
    var showKey by remember { mutableStateOf(false) }
    var model by remember { mutableStateOf(Prefs.model) }
    var liveModel by remember { mutableStateOf(Prefs.liveModel) }
    var camModel by remember { mutableStateOf(Prefs.cameraModel) }
    var camInstr by remember { mutableStateOf(Prefs.cameraInstruction) }
    var photoPrompt by remember { mutableStateOf(Prefs.photoPrompt) }
    var rate by remember { mutableStateOf(Prefs.speechRate) }
    var autoSpeak by remember { mutableStateOf(Prefs.autoSpeak) }
    var test by remember { mutableStateOf("") }
    var saved by remember { mutableStateOf("") }

    fun saveAll() {
        Prefs.apiKey = key
        Prefs.model = model.ifBlank { Defaults.MODEL }
        Prefs.liveModel = liveModel.ifBlank { Defaults.LIVE_MODEL }
        Prefs.cameraModel = camModel.ifBlank { Defaults.ASSIST_MODEL }
        Prefs.cameraInstruction = camInstr.ifBlank { Defaults.ASSIST_INSTRUCTION }
        Prefs.photoPrompt = photoPrompt.ifBlank { Defaults.PHOTO_PROMPT }
        Prefs.speechRate = rate
        Prefs.autoSpeak = autoSpeak
        saved = "저장했어요 ✓"
    }

    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SectionTitle("설정")

        Text("Gemini API 키", style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(
            value = key,
            onValueChange = { key = it.trim() },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("AIza...") },
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showKey = !showKey }) {
                    Icon(if (showKey) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, contentDescription = null)
                }
            },
        )
        Text(
            "키는 이 폰 안에만 저장돼요. 각자 자기 키를 쓰세요.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { saveAll() }) { Text("저장") }
            OutlinedButton(onClick = {
                saveAll()
                test = "확인 중..."
                scope.launch {
                    test = try {
                        val r = Gemini.generate(JSONArray().put(Gemini.userText("'연결 성공'이라고만 답해.")))
                        "✓ $r"
                    } catch (ex: Exception) {
                        "✗ ${ex.message}"
                    }
                }
            }) { Text("연결 시험") }
            TextButton(onClick = { uri.openUri("https://aistudio.google.com/apikey") }) { Text("키 발급") }
        }
        if (saved.isNotEmpty()) Text(saved, style = MaterialTheme.typography.labelSmall)
        if (test.isNotEmpty()) Text(test, style = MaterialTheme.typography.bodySmall)

        HorizontalDivider()
        Text("음성", style = MaterialTheme.typography.labelLarge)
        SwitchRow("사진 번역 답을 자동으로 읽어 주기", autoSpeak) { autoSpeak = it; Prefs.autoSpeak = it }
        Text("읽기 속도 ${"%.1f".format(rate)}배", style = MaterialTheme.typography.bodySmall)
        Slider(value = rate, onValueChange = { rate = it }, onValueChangeFinished = { Prefs.speechRate = rate }, valueRange = 0.6f..1.6f)
        TextButton(onClick = { Tts.speak("안녕하세요. 음성 출력 시험입니다.") }) { Text("🔊 음성 출력 시험") }

        HorizontalDivider()
        Text("모델 (보통은 그대로 두세요)", style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(liveModel, { liveModel = it }, Modifier.fillMaxWidth(), label = { Text("통역 모델") }, singleLine = true)
        OutlinedTextField(camModel, { camModel = it }, Modifier.fillMaxWidth(), label = { Text("카메라 라이브 모델") }, singleLine = true)
        OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(), label = { Text("사진 번역 모델") }, singleLine = true)
        TextButton(onClick = {
            liveModel = Defaults.LIVE_MODEL
            camModel = Defaults.ASSIST_MODEL
            model = Defaults.MODEL
        }) { Text("기본 모델로 되돌리기") }

        HorizontalDivider()
        Text("지시문", style = MaterialTheme.typography.labelLarge)
        OutlinedTextField(camInstr, { camInstr = it }, Modifier.fillMaxWidth(), label = { Text("카메라 라이브 지시문") }, minLines = 3)
        OutlinedTextField(photoPrompt, { photoPrompt = it }, Modifier.fillMaxWidth(), label = { Text("사진 번역 지시문") }, minLines = 3)
        TextButton(onClick = {
            camInstr = Defaults.ASSIST_INSTRUCTION
            photoPrompt = Defaults.PHOTO_PROMPT
        }) { Text("기본 지시문으로 되돌리기") }
        Button(onClick = { saveAll() }, modifier = Modifier.fillMaxWidth()) { Text("모두 저장") }

        Text(
            "M88 Brain Android v0.1 · 통역 · 카메라 라이브 · 사진 번역",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}
