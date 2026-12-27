package com.whisperstudio

import android.Manifest
import android.content.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.content.pm.PackageManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.os.PowerManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import kotlin.math.roundToInt
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class MainActivity: ComponentActivity() {
 private val mediaPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { pendingShare?.let { receive(it) }; pendingShare = null }
 private var pendingShare: Intent? = null

 override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); openRequested(intent); handleShare(intent) }
 override fun onStart() { super.onStart(); Navigation.onScreen = true }
 override fun onStop() { Navigation.onScreen = false; super.onStop() }
 private fun openRequested(intent: Intent?) {
  if (intent?.getBooleanExtra(Navigation.OPEN_WATCH, false) == true) { Navigation.watch.value++; intent.removeExtra(Navigation.OPEN_WATCH) }
 }

 /** Files shared to the app: one opens as a new project, several go to the queue. */
 private fun handleShare(intent: Intent?) {
  if (intent == null || intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_VIEW)) return
  val needed = arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
  if (Build.VERSION.SDK_INT >= 33 && needed.any { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }) {
   pendingShare = intent; mediaPermission.launch(needed)
  } else receive(intent)
 }

 private fun receive(intent: Intent) {
  @Suppress("DEPRECATION")
  val uris: List<Uri> = when (intent.action) {
   Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: emptyList()
   Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM))
   else -> listOfNotNull(intent.data)
  }
  if (uris.isEmpty()) return
  Toast.makeText(this, "جارٍ استلام ${uris.size} ملف…", Toast.LENGTH_SHORT).show()
  lifecycleScope.launch {
   // Subtitle files (by name, type, or plain text that reads as subtitles) are imported;
   // everything else opens as media.
   val (subtitles, media) = withContext(Dispatchers.IO) {
    val found = ArrayList<Pair<String, List<Cue>>>(); val rest = ArrayList<Uri>()
    for (uri in uris) {
     val (name, size) = runCatching { contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
      if (it.moveToFirst()) (it.getString(0) ?: "") to (if (it.isNull(1)) -1L else it.getLong(1)) else null } }.getOrNull() ?: ("" to -1L)
     val type = contentResolver.getType(uri).orEmpty()
     // Read as subtitles only when it is small and looks like text (a video labelled as
     // unknown data opens as media, never read into memory).
     val named = name.lowercase().let { it.endsWith(".srt") || it.endsWith(".vtt") } || type in setOf("application/x-subrip", "application/x-srt", "text/srt", "text/vtt")
     val maybe = if (size < 0) named else size <= (10L shl 20) && (named || type.startsWith("text/") || type == "application/octet-stream")
     val cues = if (maybe) runCatching { Srt.parseFile(Srt.decode(contentResolver.openInputStream(uri)!!.use { it.readBytes() })) }.getOrDefault(emptyList()) else emptyList()
     when {
      cues.isNotEmpty() -> found += name.ifBlank { "ترجمة" } to cues
      type.startsWith("video/") || type.startsWith("audio/") || !maybe -> rest += uri
     }
    }
    found to rest
   }
   val items = withContext(Dispatchers.IO) { media.mapNotNull { runCatching { Shares.adopt(this@MainActivity, it) }.getOrNull() } }
   if (items.isEmpty() && subtitles.isEmpty()) { Toast.makeText(this@MainActivity, "تعذّر فتح الملف المشارك", Toast.LENGTH_LONG).show(); return@launch }
   if (items.size == 1 && !Sessions.state.value.running) {
    Sessions.newProject(items[0].uri, items[0].name)
    if (subtitles.isEmpty()) Toast.makeText(this@MainActivity, "فُتح ${items[0].name} · اضغط «ابدأ التفريغ»", Toast.LENGTH_LONG).show()
   } else if (items.isNotEmpty()) {
    Sessions.enqueue(items)
    Toast.makeText(this@MainActivity, "أُضيف ${items.size} ملف إلى قائمة الانتظار", Toast.LENGTH_LONG).show()
   }
   val (name, cues) = subtitles.firstOrNull() ?: return@launch
   val now = Sessions.state.value
   when {
    now.running -> Toast.makeText(this@MainActivity, "التفريغ شغّال الحين · شارك الترجمة بعد ما يخلص", Toast.LENGTH_LONG).show()
    items.size > 1 -> Toast.makeText(this@MainActivity, "ملف الترجمة يُستورد مع فيديو واحد فقط", Toast.LENGTH_LONG).show()
    now.uri == null -> Toast.makeText(this@MainActivity, "افتح الفيديو أولاً ثم شارك الترجمة، أو شارك الفيديو والترجمة مع بعض", Toast.LENGTH_LONG).show()
    else -> {
     // Undoable: the cues it replaces come back with «تراجع».
     Sessions.replaceCues(cues, "استُوردت ${cues.size} سطر من $name · جاهزة للحرق")
     Navigation.burn.value++
     Toast.makeText(this@MainActivity, "استُوردت الترجمة على ${now.name} · اضبط الشكل واضغط «حرق»", Toast.LENGTH_LONG).show()
    }
   }
  }
 }

 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState)
  if (savedInstanceState == null) { openRequested(intent); handleShare(intent) }
  setContent {
   MaterialTheme(colorScheme=darkColorScheme(primary=Color(0xFF9EBBFF),secondary=Color(0xFF83D4BC),background=Color(0xFF10131C),surface=Color(0xFF181D29),surfaceVariant=Color(0xFF222838))) {
    // The interface is Arabic; keep it right-to-left even on an English system locale.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { Studio() }
   }
  }
 }
}

/** A finished diagnosis, shown at once over whichever tab is open (it used to wait as the report
 * in the Transcribe tab, out of sight of the Watch tab where it is started). */
internal object DiagnosisResult { val text = kotlinx.coroutines.flow.MutableStateFlow<String?>(null) }

/** Requests from outside the screens (a shared subtitle file): each increment opens the burn tab. */
internal object Navigation {
 val burn = kotlinx.coroutines.flow.MutableStateFlow(0)
 /** The "transcription finished" notification was tapped: open the Watch tab to review. */
 val watch = kotlinx.coroutines.flow.MutableStateFlow(0)
 const val OPEN_WATCH = "openWatch"
 /** The app is on screen (no need to notify what the user can see). */
 @Volatile var onScreen = false
}

private enum class Tab(val label: String) { Transcribe("تفريغ"), Watch("مشاهدة"), Burn("حرق"), Models("النماذج"), Settings("الإعدادات") }

/** Whisper language codes, with the languages most likely to be used first. */
private val languages = listOf(
 "auto" to "تلقائي", "multi" to "متعدد اللغات · لكل مقطع", "ar" to "العربية", "en" to "English", "ru" to "Русский", "fr" to "Français", "es" to "Español",
 "de" to "Deutsch", "tr" to "Türkçe", "fa" to "فارسی", "ur" to "اردو", "hi" to "हिन्दी", "bn" to "বাংলা", "id" to "Indonesia",
 "ms" to "Melayu", "zh" to "中文", "ja" to "日本語", "ko" to "한국어", "it" to "Italiano", "pt" to "Português", "nl" to "Nederlands",
 "pl" to "Polski", "uk" to "Українська", "he" to "עברית", "sv" to "Svenska", "el" to "Ελληνικά", "ta" to "தமிழ்", "sw" to "Kiswahili",
 "so" to "Soomaali", "tl" to "Tagalog", "vi" to "Tiếng Việt", "th" to "ไทย", "az" to "Azərbaycan", "kk" to "Қазақ", "uz" to "Oʻzbek"
)
private fun languageName(code: String) = languages.firstOrNull { it.first == code }?.second ?: code
/** One-tap setups, from measurements on the regression scenarios (talk, whispers, quiet voice,
 * music under talk, overlapping voices, whispers in a room): Parakeet Ultra at medium
 * sensitivity was best overall; the whisper boost helps only whispers and rooms; gap fill,
 * "skip nothing" and higher sensitivity gave no gain and worse timing. Smart transcription
 * re-reads the doubtful lines with a second model (Cohere, else Turbo) as suggestions to listen to before accepting.
 * Every setup uses the dialogue mix (dialogue lab, Nov 2026: better on every 5.1 recording;
 * a file without a centre channel is unchanged). */
private class Preset(val name: String, val note: String, val boost: Boolean, val smart: Boolean)
/** Ultra first, then the other Parakeet, then Turbo for when neither is installed. */
private val presetModels = listOf("ggml-parakeet-ultra-q8_0.bin", "ggml-parakeet-tdt-0.6b-v3-q8_0.bin") + Models.turbo
private val presets = listOf(
 Preset("فيلم عادي","Ultra · حساسية متوسطة · عزل الحوار عن الموسيقى",boost=false,smart=false),
 Preset("همس وأصوات واطية","مثل «فيلم عادي» + تقوية الهمس الذكية · ترفع الواطي وتترك الكلام العالي",boost=true,smart=false),
 Preset("تفريغ ذكي","Ultra للملف كله، ونموذج ثانٍ (Cohere أو Turbo) يعيد قراءة المشكوك فيه والأماكن الفاضية كاقتراحات",boost=false,smart=true),
)
/** Applies [p]; returns the name of a better model to download, if one is missing. */
private fun applyPreset(p: Preset): String? {
 val installed = Models.files.value
 val model = presetModels.firstOrNull { it in installed }
 Sessions.update { s -> s.copy(selectedModel = model ?: s.selectedModel, options = s.options.copy(quality = 1, noise = 0, boost = p.boost, sensitivity = 1,
  secondPass = true, vad = true, keepAll = false, gapFill = false, dialogue = true, boostStrong = false, smart = p.smart, smartModel = if (p.smart) "" else s.options.smartModel)) }
 if (presetModels.first() !in installed) return Models.label(presetModels.first())
 if (p.smart && ModernCatalog.COHERE !in installed && Models.turbo.none { it in installed }) return Models.label(ModernCatalog.COHERE)
 return null
}
/** Noise handling choices; the whisper boost combines with any of them. */
private val noiseChoices = listOf("بدون", "عادي", "ذكاء اصطناعي")
private fun audioHint(o: Options) = listOfNotNull(
 when (o.noise) {
  1 -> "يزيل الضوضاء الثابتة (مكيف، مروحة، زحمة) بعد أخذ بصمتها من فترات الصمت."
  2 -> "شبكة عصبية (DPDFNet) تخفف الموسيقى والريح والضوضاء المتغيرة: نص الصوت منقّى ونصه أصلي، عشان ما يضيع الهمس. أحسن للمقاطع اللي فيها موسيقى. أبطأ في المرة الأولى، ويُحفظ الصوت المنقّى لإعادة التفريغ."
  else -> "يزيل الطنين ويضبط مستوى الصوت."
 },
 if (o.boost && !o.boostStrong) (if (o.noise > 0) "بعدها " else "") + "يرفع الأجزاء الواطية بس (الهمس والكلام البعيد) ويترك الكلام العالي مثل ما هو، ويرفع حساسية كشف الكلام." else null,
 if (o.boost && o.boostStrong) (if (o.noise > 0) "بعدها " else "") + "يرفع كل شي واطي بقوة، حتى الفراغات بين الكلمات: أحسن للمشاهد اللي كلها همس تحت موسيقى، بس يضر الكلام العالي والمتداخل." else null,
 if (o.boost && o.noise == 2) "الذكاء الاصطناعي قد يُضعف الهمس الخفيف جداً؛ إذا ضاع كلام جرّب «عادي»." else null
).joinToString(" ")
/** Why smart transcription will or will not run with the current choices. */
/** Gap fill, in the Transcribe tab and in Settings (Parakeet only). */
private const val GAP_HINT = "بعد التفريغ يعيد قراءة الكلام اللي ما انكتب له شي: كلمات بلغة ثانية، أو صوت واطي جنب كلام عادي (يرفعه مثل تقوية الهمس). الكلمات اللي يلقاها تطلع اقتراحات: اسمع كل واحد وقرر، لا تقبلها كلها مرة وحدة. التفريغ نفسه ما يتغير."

/** The model smart transcription uses, chosen where the option is switched on. */
@Composable private fun SmartModelPicker(s: StudioState) {
 val files by Models.files.collectAsStateWithLifecycle()
 var open by remember { mutableStateOf(false) }
 Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.padding(start=4.dp)) {
  Text("نموذج التفريغ الذكي:",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
  Box {
   TextButton(enabled=!s.running,onClick={ open=true }) { Text(if(s.options.smartModel.isBlank() || s.options.smartModel !in files) "تلقائي · " + (Models.smartModel(s.options,s.selectedModel)?.let(Models::label) ?: "ما فيه نموذج ثانٍ") else Models.label(s.options.smartModel)) }
   DropdownMenu(expanded=open,onDismissRequest={ open=false }) {
    DropdownMenuItem(text={Text(if(s.options.readsTrack(s.selectedModel)) "تلقائي · دون Large" else "تلقائي · Cohere ثم أفضل Turbo")},onClick={ Sessions.update { it.copy(options=it.options.copy(smartModel="")) }; open=false })
    files.filter { it != s.selectedModel }.forEach { f -> DropdownMenuItem(text={Text(Models.label(f))},onClick={ Sessions.update { it.copy(options=it.options.copy(smartModel=f)) }; open=false }) }
   }
  }
 }
}

private fun smartHint(s: StudioState): String {
 val model = Models.smartModel(s.options, s.selectedModel)
 return when {
  model==null && s.options.readsTrack(s.selectedModel) -> "ثبّت Cohere Nano أو اختر نموذج المراجعة يدويًا. لن يعمل Large تلقائيًا."
  model != null -> "بعد التفريغ يعيد المقاطع المشكوك فيها بـ ${Models.label(model)}، وتطلع لك اقتراحات تقبلها أو ترفضها."
  else -> "يحتاج نموذجًا ثانيًا: نزّل Cohere Transcribe 2 Nano من تبويب النماذج (للروسي: Large v3 Turbo)."
 }
}
private fun qualityName(q: Int) = when(q) { 0 -> "سريع"; 1 -> "ذكي"; else -> "الدقة القصوى" }

/** Bidi-isolated so "start → end" never flips inside Arabic text. */
private val isolateLtr = Char(0x2066)
private val popIsolate = Char(0x2069)
private fun range(a: Long, b: Long) = "$isolateLtr${Srt.time(a)} → ${Srt.time(b)}$popIsolate"

/** Shared switch for the black performance screen. */
private object Performance { val on = kotlinx.coroutines.flow.MutableStateFlow(false) }

@Composable private fun Studio() {
 val s by Sessions.state.collectAsStateWithLifecycle()
 val burn by Burns.state.collectAsStateWithLifecycle()
 val performance by Performance.on.collectAsStateWithLifecycle()
 var tab by rememberSaveable { mutableStateOf(Tab.Transcribe) }
 // The app crashed last time: show what happened, to copy and send.
 val crashContext = LocalContext.current
 var crash by remember { mutableStateOf(CrashLog.take(crashContext)) }
 crash?.let { report -> AlertDialog(onDismissRequest = { crash = null }, title = { Text("التطبيق طاح آخر مرة") },
  text = { Column {
   Text("انسخ التقرير وأرسله، عشان أعرف وين الخلل بالضبط.", style = MaterialTheme.typography.bodySmall)
   Spacer(Modifier.height(8.dp))
   Box(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
     Text(report, style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace))
    }
   }
  } },
  confirmButton = { TextButton(onClick = { (crashContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Crash", report))
   Toast.makeText(crashContext, "نُسخ التقرير", Toast.LENGTH_SHORT).show() }) { Text("نسخ") } },
  dismissButton = { TextButton(onClick = { crash = null }) { Text("تم") } }) }
 // A subtitle file shared to the app opens the burn screen.
 val burnRequest by Navigation.burn.collectAsStateWithLifecycle()
 LaunchedEffect(burnRequest) { if (burnRequest > 0) tab = Tab.Burn }
 val watchRequest by Navigation.watch.collectAsStateWithLifecycle()
 LaunchedEffect(watchRequest) { if (watchRequest > 0) { tab = Tab.Watch; Navigation.watch.value = 0 } }
 // After a whole burn: the original goes to the trash once the user allows it (Android asks,
 // unless the app may manage media).
 val studioContext = LocalContext.current
 val trashLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
  val moved = r.resultCode == android.app.Activity.RESULT_OK
  Burns.update { it.copy(trash = null, message = it.message + if (moved) " · نُقل الأصل لسلة المحذوفات" else " · الأصل باقٍ") }
 }
 LaunchedEffect(burn.trash) {
  val uri = burn.trash ?: return@LaunchedEffect
  runCatching { MediaStore.createTrashRequest(studioContext.contentResolver, listOf(Uri.parse(uri)), true) }
   .onSuccess { trashLauncher.launch(androidx.activity.result.IntentSenderRequest.Builder(it.intentSender).build()) }
   .onFailure { Burns.update { b -> b.copy(trash = null, message = b.message + " · تعذّر نقل الأصل للسلة") } }
 }
 var help by rememberSaveable { mutableStateOf(false) }
 val busy = s.running || burn.running
 // Left alone during a job: keep the screen from timing out and, after 30 s
 // without a touch, switch to the black performance screen (all cores stay on).
 val activity = androidx.activity.compose.LocalActivity.current
 val lifecycle = LocalLifecycleOwner.current.lifecycle
 var lastTouch by remember { mutableLongStateOf(System.currentTimeMillis()) }
 val auto = busy && s.options.autoPerformance && !performance
 DisposableEffect(auto, activity) {
  if (auto) activity?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
  onDispose { if (auto) activity?.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
 }
 LaunchedEffect(auto, lastTouch) {
  if (!auto) return@LaunchedEffect
  delay(30_000)
  if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) Performance.on.value = true
 }
 // The job ended on the performance screen: back to the app (after a moment, so the short
 // gap between two queued files does not count), unless the screen should go to sleep.
 LaunchedEffect(performance, busy, s.options.sleepAfter) {
  if (performance && !busy && !s.options.sleepAfter) { delay(2500); Performance.on.value = false }
 }
 if (performance) { PerformanceScreen(s, burn, done = !busy, sleep = s.options.sleepAfter) { Performance.on.value = false; lastTouch = System.currentTimeMillis() }; return }
 Scaffold(
  modifier=Modifier.fillMaxSize().pointerInput(Unit) {
   awaitPointerEventScope { while (true) { awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial); lastTouch = System.currentTimeMillis() } }
  },
  topBar={
   Surface { Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal=16.dp,vertical=12.dp),verticalAlignment=Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
     Text("WhisperStudio Lab",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold)
     Text(if(s.options.deepRecovery && Models.isParakeet(s.selectedModel)) "${tab.label} · استعادة موسّعة" else tab.label,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.secondary)
    }
    if(s.running) Text("${s.progress}%",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
    TextButton(onClick={help=true}) { Text("التعليمات") }
   } }
  },
  bottomBar={
   NavigationBar {
    Tab.entries.forEach { t ->
     NavigationBarItem(selected=tab==t,onClick={tab=t},label={Text(t.label)},icon={
      Icon(when(t) { Tab.Transcribe->Icons.Default.Edit; Tab.Watch->Icons.Default.PlayArrow; Tab.Burn->Icons.Default.Build; Tab.Models->Icons.Default.List; Tab.Settings->Icons.Default.Settings },contentDescription=null)
     })
    }
   }
  }
 ) { insets ->
  val modifier=Modifier.padding(insets).fillMaxSize()
  when(tab) {
   Tab.Transcribe -> TranscribeScreen(s,modifier,onSettings={tab=Tab.Settings},onModels={tab=Tab.Models},onPlayCue={ ms -> Playback.pendingSeek=ms; tab=Tab.Watch })
   Tab.Watch -> WatchScreen(s,modifier,onOpen={tab=Tab.Transcribe},onBurn={tab=Tab.Burn})
   Tab.Burn -> BurnScreen(s,modifier)
   Tab.Models -> ModelsScreen(modifier,s)
   Tab.Settings -> SettingsScreen(s,modifier,onModels={tab=Tab.Models})
  }
 }
 val diagnosis by DiagnosisResult.text.collectAsStateWithLifecycle()
 diagnosis?.let { text -> AlertDialog(onDismissRequest = { DiagnosisResult.text.value = null }, title = { Text("نتيجة التشخيص") },
  text = { Column(Modifier.heightIn(max=460.dp).verticalScroll(rememberScrollState())) { DiagnosticPlayer(); Text(text,style=MaterialTheme.typography.bodyMedium) } },
  confirmButton = { TextButton(onClick = { DiagnosisResult.text.value = null }) { Text("تم") } },
  dismissButton = { TextButton(onClick = { (crashContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Diagnosis", text))
   Toast.makeText(crashContext, "نُسخت النتيجة", Toast.LENGTH_SHORT).show() }) { Text("نسخ") } }) }
 if(help) AlertDialog(onDismissRequest={help=false},title={Text("طريقة الاستخدام")},text={ Column(Modifier.verticalScroll(rememberScrollState())) { Guide() } },confirmButton={TextButton(onClick={help=false}){Text("تمام")}})

}

// ───────────────────────── Transcribe ─────────────────────────

@Composable private fun TranscribeScreen(s: StudioState, modifier: Modifier, onSettings: ()->Unit, onModels: ()->Unit, onPlayCue: (Long)->Unit) {
 val context=LocalContext.current
 val scope=rememberCoroutineScope()
 var confirmStart by remember { mutableStateOf(false) }
 var showProjects by remember { mutableStateOf(false) }
 var shiftDialog by remember { mutableStateOf(false) }
 var exporting by remember { mutableStateOf(false) }
 val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
  if(uri!=null) {
   runCatching { context.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
   // A new file opens a new project; the current one stays in the library.
   scope.launch { selectMedia(context,uri) }
  }
 }
 val queuePicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
  if(uris.isNotEmpty()) scope.launch {
   val items=withContext(Dispatchers.IO) { uris.mapNotNull { u -> runCatching { context.contentResolver.takePersistableUriPermission(u,Intent.FLAG_GRANT_READ_URI_PERMISSION)
    QueueItem(u.toString(), context.contentResolver.query(u,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { c -> if(c.moveToFirst()) c.getString(0) else null } ?: "ملف") }.getOrNull() } }
   Sessions.enqueue(items)
  }
 }
 val job by Burns.state.collectAsStateWithLifecycle()
 val installedModels by Models.files.collectAsStateWithLifecycle()
 val needsModel = s.selectedModel.isBlank() || s.selectedModel !in installedModels
 var moreAudio by rememberSaveable { mutableStateOf(false) }
 val problem = startProblem(s)
 val limit = if(s.options.maxChars>0) s.options.maxChars else 42
 val lines = s.options.lines
 val hasLong = !s.running && s.cues.any { c -> c.text.lines().size > lines || c.text.lines().any { it.codePointCount(0,it.length) > limit } }
 Column(modifier.padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
  Spacer(Modifier.height(2.dp))
  // File, model and audio setup fold away once there is a transcript, so the cues get the screen.
  val hasCues = s.cues.isNotEmpty()
  var setup by rememberSaveable(s.project) { mutableStateOf(!hasCues) }
  LaunchedEffect(s.running) { if (s.running) setup = false }
  val setupShown = setup || (!hasCues && !s.running)
  // The settings scroll inside the space left; the start button below them always shows.
  if (setupShown) Column(Modifier.weight(1f, fill = false),verticalArrangement=Arrangement.spacedBy(10.dp)) {
  Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
  Card(Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceVariant)) {
   Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
    Row(verticalAlignment=Alignment.CenterVertically) {
     Text(if(s.uri==null) "تفريغ جديد" else s.name,style=MaterialTheme.typography.titleMedium,
      maxLines=2,overflow=TextOverflow.Ellipsis,modifier=Modifier.weight(1f))
     TextButton(enabled=!s.running,onClick={ showProjects=true }) { Text("مشاريعي") }
     if(s.uri!=null) IconButton(enabled=!s.running,onClick={ if(!Sessions.closeProject()) Toast.makeText(context,"انتظر انتهاء العمل الجاري",Toast.LENGTH_SHORT).show() }) {
      Icon(Icons.Filled.Close,contentDescription="إغلاق المشروع") }
    }
    FilledTonalButton(enabled=!s.running,onClick={ picker.launch(arrayOf("video/*","audio/*")) },modifier=Modifier.fillMaxWidth()) {
     Text(if(s.uri==null) "اختر فيديو أو صوت" else "فتح ملف جديد")
    }
   }
  }
  s.uri?.let { source ->
   val uri=remember(source) { Uri.parse(source) }
   val tracks by produceState(emptyList<String>(),source) { value=withContext(Dispatchers.IO) { AudioTracks.names(context,uri) } }
   if(tracks.size>1) {
    var selected by remember(source) { mutableIntStateOf(AudioTracks.selected(context,uri)) }
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
     (listOf("المسار التلقائي")+tracks).forEachIndexed { i,label ->
      FilterChip(selected==i-1,onClick={ AudioTracks.choose(context,uri,i-1);Waves.invalidate();selected=i-1 },enabled=!s.running,label={Text(label)})
     }
    }
   }
  }
  // Several files at once: picked here, transcribed one after another.
  val queueShown = s.queue.isNotEmpty() || s.queueActive || s.queueDone.isNotEmpty()
  Card(Modifier.fillMaxWidth()) {
   Column(Modifier.padding(horizontal=14.dp,vertical=8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
    Row(verticalAlignment=Alignment.CenterVertically) {
     Column(Modifier.weight(1f)) {
      Text("نموذج التفريغ",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
      Text(if(needsModel) "اختر نموذجاً أولاً" else Models.shortLabel(s.selectedModel),style=MaterialTheme.typography.titleSmall,maxLines=2,overflow=TextOverflow.Ellipsis)
     }
     TextButton(onClick=onModels) { Text(if(needsModel) "النماذج" else "تغيير") }
    }
    HorizontalDivider()
    Row(verticalAlignment=Alignment.CenterVertically) {
     Text("لغة التسجيل",modifier=Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
     TextButton(onClick=onSettings) { Text(languageName(s.options.language)+(if(s.options.translate) " ← EN" else "")) }
    }
    Text("جودة التفريغ",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
     listOf("سريع","متوازن","أعلى دقة").forEachIndexed { q,title ->
      FilterChip(selected=s.options.quality==q,enabled=!s.running,onClick={
       Sessions.update { st -> st.copy(options=st.options.copy(quality=q,gapFill=q>0,secondPass=q>0,deepRecovery=st.options.deepRecovery && q>0)) }
      },label={ Text(title) })
     }
    }
    if(s.selectedModel.contains("parakeet-ultra",ignoreCase=true)) {
     Toggle("قراءة المسار كاملًا","يفحص Ultra ما بين الجمل وحدود الكلام بسياق إضافي حتى ثانية من كل جهة. راجع الاقتراحات في «مشاهدة».",s.options.ultraTrack,!s.running) { v ->
      Sessions.update { st -> st.copy(options=st.options.copy(ultraTrack=v)) }
     }
     if(s.options.ultraTrack) Hint(if(s.options.smart && s.options.quality>0) "المراجعة الإضافية للفجوات والأسطر المشكوك فيها فقط. اختر Cohere Nano للمراجعة الخفيفة." else "المسار كامل، وقد يظل الكلام الخافت أو المتداخل صعبًا على النموذج.")
    }
    if(Models.isParakeet(s.selectedModel)) Toggle("استعادة الكلمات القصيرة","يفحص الفجوات بدقة أعلى ويستغرق وقتاً أطول.",s.options.deepRecovery && s.options.gapFill && s.options.secondPass && s.options.vad && s.options.recoverySeconds>0 && s.options.quality>0,!s.running) { v ->
     Sessions.update { st -> st.copy(options=if(v) st.options.copy(deepRecovery=true,quality=2,vad=true,gapFill=true,secondPass=true,recoverySeconds=maxOf(20,st.options.recoverySeconds)) else st.options.copy(deepRecovery=false)) }
    }
   }
  }
  if(!queueShown) TextButton(enabled=!s.running,onClick={ queuePicker.launch(arrayOf("video/*","audio/*")) },modifier=Modifier.fillMaxWidth()) { Text("اختيار عدة ملفات") }
  // Queue: several files transcribed one after another (each becomes a project), with the state
  // of each: done (tap to open), the one running, the ones waiting.
  if(queueShown) Card(Modifier.fillMaxWidth()) {
   Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(2.dp)) {
    Row(verticalAlignment=Alignment.CenterVertically) {
     Text("قائمة الانتظار",style=MaterialTheme.typography.titleSmall,modifier=Modifier.weight(1f))
     TextButton(onClick={ queuePicker.launch(arrayOf("video/*","audio/*")) }) { Text("+ ملفات") }
    }
    s.queueDone.forEach { d -> Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth().clickable(enabled=!s.running && d.ok) { Sessions.openProject(d.project) }) {
     Text((if(d.ok) "✓ " else "✗ ")+d.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodySmall,modifier=Modifier.weight(1f).padding(vertical=6.dp))
     Text(d.note+(if(d.ok) " · افتح" else ""),style=MaterialTheme.typography.labelSmall,color=if(d.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
    } }
    if(s.queueActive && s.running) Text("🔄 "+s.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodySmall,modifier=Modifier.padding(vertical=6.dp))
    s.queue.forEachIndexed { i, item -> Row(verticalAlignment=Alignment.CenterVertically) {
     Text("⏳ "+item.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodySmall,modifier=Modifier.weight(1f))
     TextButton(onClick={ Sessions.dequeue(i) }) { Text("إزالة") }
    } }
    if(s.queueActive) OutlinedButton(onClick={ Sessions.stopQueue() },modifier=Modifier.fillMaxWidth()) { Text("إيقاف القائمة بعد الملف الحالي") }
    else Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
     Button(enabled=!s.running && s.selectedModel.isNotBlank() && s.queue.isNotEmpty(),onClick={ Sessions.update { it.copy(queueDone=emptyList()) }; if(Sessions.nextFromQueue()!=null) start(context,permission) },modifier=Modifier.weight(1f)) { Text("ابدأ القائمة") }
     if(s.queueDone.isNotEmpty()) OutlinedButton(onClick={ Sessions.update { it.copy(queueDone=emptyList()) } }) { Text("مسح النتائج") }
    }
    Hint("كل فيديو يتفرّغ بالإعدادات الحالية ويتحفظ مشروع لحاله، حتى والشاشة مطفية. اضغط على اللي خلص يفتح مشروعه. وتقدر تشارك عدة فيديوهات من الاستوديو للتطبيق.")
   }
  }
  if(job.running) Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(12.dp)) {
   Text(job.message,style=MaterialTheme.typography.bodySmall); LinearProgressIndicator(progress={job.progress/100f},modifier=Modifier.fillMaxWidth().padding(top=4.dp))
  } }
  OutlinedButton(onClick={moreAudio=!moreAudio},modifier=Modifier.fillMaxWidth()) {
   Text(if(moreAudio) "إخفاء خيارات الصوت" else "تحسين الصوت والمراجعة ▾")
  }
  if(moreAudio) Column {
   TextButton(onClick=onSettings) { Text("كل إعدادات التفريغ") }
   Row(verticalAlignment=Alignment.CenterVertically) {
    Text("تحسين الصوت قبل التفريغ",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.weight(1f))
    var presetMenu by remember { mutableStateOf(false) }
    Box {
     TextButton(enabled=!s.running,onClick={presetMenu=true}) { Text("إعداد جاهز ▾") }
     DropdownMenu(expanded=presetMenu,onDismissRequest={presetMenu=false}) {
      presets.forEach { p -> DropdownMenuItem(text={ Column { Text(p.name); Text(p.note,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant) } },
       onClick={ presetMenu=false; val missing=applyPreset(p); Toast.makeText(context,if(missing!=null) "طُبّق «${p.name}» · للأفضل نزّل $missing" else "طُبّق «${p.name}»",Toast.LENGTH_SHORT).show() }) }
     }
    }
   }
   // Two independent choices: the whisper boost, and how noise is removed.
   Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
    FilterChip(selected=s.options.boost,enabled=!s.running,onClick={ Sessions.update { it.copy(options=it.options.copy(boost=!it.options.boost)) } },label={Text("تقوية الهمس")})
    FilterChip(selected=s.options.dialogue,enabled=!s.running,onClick={ Sessions.update { it.copy(options=it.options.copy(dialogue=!it.options.dialogue)) } },label={Text("عزل الحوار")})
    Text("· الضوضاء:",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    noiseChoices.forEachIndexed { index, label ->
     FilterChip(selected=s.options.noise==index,enabled=!s.running,onClick={ Sessions.update { it.copy(options=it.options.copy(noise=index)) } },label={Text(label)})
    }
   }
   if(s.options.boost) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
    Text("التقوية:",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    FilterChip(selected=!s.options.boostStrong,enabled=!s.running,onClick={ Sessions.update { it.copy(options=it.options.copy(boostStrong=false)) } },label={Text("ذكية")})
    FilterChip(selected=s.options.boostStrong,enabled=!s.running,onClick={ Sessions.update { it.copy(options=it.options.copy(boostStrong=true)) } },label={Text("قوية")})
   }
   Explain("ⓘ وش تسوي خيارات الصوت؟", listOfNotNull(audioHint(s.options),
    if(s.options.dialogue) "عزل الحوار: يفصل الحوار عن الموسيقى والمؤثرات. في أفلام 5.1 ياخذ القناة المركزية، وفي الستيريو يبقي اللي في المنتصف (الكلام) وينزّل اللي على الجوانب. الهمس في المنتصف ما ينقص." else null).joinToString("\n"))
   Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.padding(top=4.dp)) {
    FilterChip(selected=s.options.smart,enabled=!s.running,onClick={ Sessions.update { it.copy(options=it.options.copy(smart=!it.options.smart)) } },label={Text("مراجعة بنموذج ثانٍ")})
    Folded(if(s.options.smart) smartHint(s) else "نموذج سريع للكل، ثم نموذج ثاني للمشكوك فيه فقط.",Modifier.padding(start=8.dp).weight(1f))
   }
   if(s.options.smart) SmartModelPicker(s)
   if(Models.isParakeet(s.selectedModel)) Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.padding(top=4.dp)) {
    FilterChip(selected=s.options.gapFill,enabled=!s.running,onClick={ Sessions.update { it.copy(options=it.options.copy(gapFill=!it.options.gapFill)) } },label={Text(Gaps.LABEL)})
    Folded(GAP_HINT,Modifier.padding(start=8.dp).weight(1f))
   }
  }
  BatteryBanner()
  }
  // Action
  if(!s.running && needsModel) {
   Button(onClick=onModels,modifier=Modifier.fillMaxWidth().height(52.dp)) {
    Text(if(installedModels.isEmpty()) "تنزيل نموذج أو استيراده" else "اختيار نموذج مثبت")
   }
  } else if(!s.running && s.uri!=null) {
   val resume = s.resumeMs?.takeIf { s.cues.isNotEmpty() }
   if(resume!=null) {
    Button(enabled=problem==null,onClick={ start(context,permission,resume=true) },modifier=Modifier.fillMaxWidth().height(52.dp)) { Text("متابعة من ${Srt.time(resume)}",style=MaterialTheme.typography.titleMedium) }
    OutlinedButton(enabled=problem==null,onClick={ confirmStart=true },modifier=Modifier.fillMaxWidth()) { Text("ابدأ من البداية") }
   } else Button(enabled=problem==null,onClick={ if(s.cues.isNotEmpty()) confirmStart=true else start(context,permission) },modifier=Modifier.fillMaxWidth().height(52.dp)) { Text("ابدأ التفريغ",style=MaterialTheme.typography.titleMedium) }
   if(s.uri!=null) Text(problem ?: s.status,style=MaterialTheme.typography.bodySmall,color=if(problem!=null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)

  }
  }
  if (hasCues || s.running) {
   var pulled by remember { mutableFloatStateOf(0f) }
   Surface(color=MaterialTheme.colorScheme.surfaceVariant,shape=RoundedCornerShape(10.dp),modifier=Modifier.fillMaxWidth()
    .pointerInput(Unit) { detectVerticalDragGestures(onDragStart={ pulled=0f }, onDragEnd={ if(pulled < -24.dp.toPx()) setup=false else if(pulled > 24.dp.toPx()) setup=true; pulled=0f }) { change, dy -> change.consume(); pulled += dy } }
    .clickable { setup=!setup }) {
    Row(Modifier.padding(horizontal=12.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
     Text(if(setupShown) "إخفاء الملف والإعدادات" else s.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelLarge,modifier=Modifier.weight(1f))
     Text(if(setupShown) "▴" else "الملف والتشغيل ▾",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
    }
   }
  }
  if(s.running) {
   Card(Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceVariant)) {
    Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
     Text(s.status,style=MaterialTheme.typography.bodyMedium)
     LinearProgressIndicator(progress={s.progress/100f},modifier=Modifier.fillMaxWidth())
     Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
      OutlinedButton(onClick={context.startService(Intent(context,TranscriptionService::class.java).setAction(TranscriptionService.ACTION_CANCEL))},modifier=Modifier.weight(1f)) { Text("إيقاف") }
      Button(onClick={ Performance.on.value = true },modifier=Modifier.weight(1.4f)) { Text("وضع الأداء") }
     }
     Hint("وضع الأداء: شاشة سوداء بأقل إضاءة تُبقي كل الأنوية تعمل بأقصى سرعة. اقلب الجوال على وجهه، وللخروج اسحب للأعلى أو اضغط 3 مرات.")
    }
   }
  }
  var reportOpen by remember(s.report) { mutableStateOf(false) }
  s.report?.let { report -> if(!s.running) {
   val heading=if(report.startsWith("تشخيص")) "تقرير التشخيص" else "تقرير الجودة"
   TextButton(onClick={reportOpen=true},modifier=Modifier.fillMaxWidth()) { Text("عرض $heading") }
   if(reportOpen) AlertDialog(onDismissRequest={reportOpen=false},title={Text(heading)},
    text={Text(report,modifier=Modifier.verticalScroll(rememberScrollState()),style=MaterialTheme.typography.bodyMedium)},
    confirmButton={TextButton(onClick={reportOpen=false}) { Text("تم") }},
    dismissButton={ Row {
     TextButton(onClick={ (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Report",report)); Toast.makeText(context,"نُسخ",Toast.LENGTH_SHORT).show() }) { Text("نسخ") }
     TextButton(onClick={reportOpen=false; Sessions.update { it.copy(report=null) }}) { Text("إخفاء") }
    } })
  } }
  // Results
  val assistantNow by Assistant.state.collectAsStateWithLifecycle()
  var suggestionsDialog by remember { mutableStateOf(false) }
  if(suggestionsDialog) SuggestionsDialog(s,onDismiss={suggestionsDialog=false},onPlay={ suggestionsDialog=false; onPlayCue(it) })
  if(assistantNow.running || assistantNow.message.isNotEmpty() || s.suggestions.isNotEmpty()) Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(horizontal=12.dp,vertical=8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
   Row(verticalAlignment=Alignment.CenterVertically) {
    Text(if(assistantNow.running) assistantNow.message else assistantNow.message.ifEmpty { "اقتراحات التصحيح" },style=MaterialTheme.typography.bodySmall,modifier=Modifier.weight(1f),maxLines=2,overflow=TextOverflow.Ellipsis)
    if(assistantNow.running) TextButton(onClick={ Assistant.cancel(context) }) { Text("إيقاف") }
    else if(s.suggestions.isEmpty()) TextButton(onClick={ Assistant.update { it.copy(message="") } }) { Text("إخفاء") }
   }
   if(assistantNow.running) LinearProgressIndicator(progress={assistantNow.progress/100f},modifier=Modifier.fillMaxWidth())
   if(s.suggestions.isNotEmpty()) Button(onClick={ suggestionsDialog=true },modifier=Modifier.fillMaxWidth()) { Text("مراجعة اقتراحات التصحيح · ${s.suggestions.size}") }
  } }
  var searching by rememberSaveable { mutableStateOf(false) }
  var reviewing by rememberSaveable { mutableStateOf(false) }
  var overlaps by rememberSaveable { mutableStateOf(false) }
  var corrected by rememberSaveable { mutableStateOf(false) }
  var reading by rememberSaveable { mutableStateOf(false) }
  var readingFix by remember { mutableStateOf<Readability.Plan?>(null) }
  var shotsFor by remember { mutableStateOf<String?>(null) }
  var assistantDialog by remember { mutableStateOf(false) }
  var notesDialog by remember { mutableStateOf(false) }
  val assistant by Assistant.state.collectAsStateWithLifecycle()
  if(assistantDialog) AssistantDialog(s,onDismiss={assistantDialog=false},onModels={ assistantDialog=false; onModels() },onNotes={ assistantDialog=false; notesDialog=true })
  if(notesDialog) assistant.notes?.let { NotesDialog(it,assistant.notesUri,onDismiss={notesDialog=false}) }
  var speakersDialog by remember { mutableStateOf(false) }
  if(speakersDialog) SpeakersDialog(s,onDismiss={speakersDialog=false},onDetect={ speakersDialog=false; start(context,permission,speakers=true) })
  var query by rememberSaveable { mutableStateOf("") }
  var exportMenu by remember { mutableStateOf(false) }
  var refineFor by remember { mutableStateOf<List<Cue>?>(null) }
  refineFor?.let { cues -> RefineDialog(s, cues, onDismiss={refineFor=null}) { model, chosen -> refineFor=null; start(context,permission,ranges=Refine.ranges(chosen),model=model) } }
  fun save(format: ExportFormat, share: Boolean) {
   exporting=true; val cues=s.cues.toList()
   scope.launch {
    val result=withContext(Dispatchers.IO) { runCatching { export(context,cues,s.name,format) } }
    exporting=false
    result.onSuccess { (name,uri) ->
     if(share) context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(format.mime).putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"مشاركة الترجمة"))
     else Toast.makeText(context,"حُفظ في التنزيلات/WhisperStudioLab: $name",Toast.LENGTH_LONG).show()
    }.onFailure { Toast.makeText(context,"تعذّر الحفظ: ${it.message}",Toast.LENGTH_LONG).show() }
   }
  }
  if(hasCues && !s.running && !setupShown) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
   Button(enabled=!exporting,onClick={save(ExportFormat.Srt,false)},modifier=Modifier.weight(1f)) { Text("حفظ SRT") }
   OutlinedButton(enabled=!exporting,onClick={save(ExportFormat.Srt,true)},modifier=Modifier.weight(1f)) { Text("مشاركة SRT") }
  }
  if(hasCues) Row(verticalAlignment=Alignment.CenterVertically) {
   Text("المقاطع · ${s.cues.size}",style=MaterialTheme.typography.titleSmall,modifier=Modifier.weight(1f))
   if(!s.running && (s.canUndo || s.canRedo)) {
    TextButton(enabled=s.canUndo,onClick={Sessions.undo()},contentPadding=PaddingValues(horizontal=6.dp)) { Text("↶",style=MaterialTheme.typography.titleMedium) }
    TextButton(enabled=s.canRedo,onClick={Sessions.redo()},contentPadding=PaddingValues(horizontal=6.dp)) { Text("↷",style=MaterialTheme.typography.titleMedium) }
   }
   if(s.cues.isNotEmpty()) IconButton(onClick={ searching=!searching; if(!searching) query="" }) {
    Icon(if(searching) Icons.Filled.Close else Icons.Filled.Search,contentDescription=if(searching) "إغلاق البحث" else "بحث") }
   if(!s.running && s.cues.isNotEmpty()) Box {
    TextButton(enabled=!exporting,onClick={exportMenu=true},contentPadding=PaddingValues(horizontal=8.dp)) { Text("المزيد ▾") }
    DropdownMenu(expanded=exportMenu,onDismissRequest={exportMenu=false}) {
     ExportFormat.entries.forEach { f -> DropdownMenuItem(text={Text("حفظ ${f.label}")},onClick={ exportMenu=false; save(f,false) }) }
     HorizontalDivider()
     DropdownMenuItem(text={Text("مشاركة SRT")},onClick={ exportMenu=false; save(ExportFormat.Srt,true) })
     DropdownMenuItem(text={Text("ضبط توقيت الترجمة كلها")},onClick={ exportMenu=false; shiftDialog=true })
     DropdownMenuItem(text={Text(if(s.speakers.isEmpty()) "تمييز المتحدثين" else "المتحدثون…")},onClick={ exportMenu=false
      if(s.speakers.isEmpty()) start(context,permission,speakers=true) else speakersDialog=true })
     DropdownMenuItem(text={Text("قراءة الأصوات المتداخلة")},onClick={ exportMenu=false; start(context,permission,voices=true) })
     DropdownMenuItem(text={Text(if(s.options.noise==2) "تصدير الصوت المنقّى بالذكاء الاصطناعي (WAV 48kHz)" else "تصدير الصوت المحسّن (WAV)")},enabled=!job.running,onClick={ exportMenu=false
      BurnService.exportAudio(context, s.options.audioFlags(), s.options.noise==2); Toast.makeText(context,"بدأ التصدير · يُحفظ في Music/WhisperStudio",Toast.LENGTH_SHORT).show() })
     DropdownMenuItem(text={Text("نسخ النص")},onClick={ exportMenu=false
      (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Transcript",plainText(s.cues,s.speakers,s.options)))
      Toast.makeText(context,"نُسخ النص",Toast.LENGTH_SHORT).show() })
    }
   }
  }
  // Filters: each shows only the cues that need a look.
  val doubtful = s.cues.count { it.doubt.isNotEmpty() }
  val overlapping = s.cues.count { it.overlap }
  val fixedCount = s.cues.count { it.ai }
  val hardToRead = remember(s.cues, s.options.maxChars, s.options.language) { Readability.issues(s.cues, s.options.maxChars, Readability.language(s.options)).size }
  if(doubtful>0 || overlapping>0 || fixedCount>0 || hardToRead>0 || s.suggestions.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
   if(s.suggestions.isNotEmpty()) AssistChip(onClick={ suggestionsDialog=true },label={Text("اقتراحات · ${s.suggestions.size}")})
   if(doubtful>0 || reviewing) FilterChip(selected=reviewing,onClick={reviewing=!reviewing; if(reviewing) { overlaps=false; corrected=false; reading=false } },label={Text("مراجعة · $doubtful")})
   if(overlapping>0 || overlaps) FilterChip(selected=overlaps,onClick={overlaps=!overlaps; if(overlaps) { reviewing=false; corrected=false; reading=false } },label={Text("تداخل · $overlapping")})
   if(fixedCount>0 || corrected) FilterChip(selected=corrected,onClick={corrected=!corrected; if(corrected) { reviewing=false; overlaps=false; reading=false } },label={Text("مصحّح · $fixedCount")})
   if(hardToRead>0 || reading) FilterChip(selected=reading,onClick={reading=!reading; if(reading) { reviewing=false; overlaps=false; corrected=false } },label={Text("قراءة · $hardToRead")})
  }
  if(s.speakers.isNotEmpty() && s.cues.isNotEmpty()) SpeakerBar(s) { speakersDialog=true }
  if(searching) {
   var replacement by rememberSaveable { mutableStateOf("") }
   OutlinedTextField(value=query,onValueChange={query=it},singleLine=true,modifier=Modifier.fillMaxWidth(),
    placeholder={Text("ابحث في النص…")},supportingText={ if(query.isNotBlank()) Text("${s.cues.count { it.text.contains(query.trim(),ignoreCase=true) }} نتيجة") })
   if(!s.running) Row(verticalAlignment=Alignment.CenterVertically) {
    OutlinedTextField(value=replacement,onValueChange={replacement=it},singleLine=true,modifier=Modifier.weight(1f),placeholder={Text("استبدال بـ…")})
    TextButton(enabled=query.isNotBlank(),onClick={ val n=Sessions.replaceAll(query.trim(),replacement); Toast.makeText(context,"استُبدل في $n مقطع · ↶ للتراجع",Toast.LENGTH_SHORT).show() }) { Text("استبدال الكل") }
   }
  }
  if(reviewing && !s.running) {
   val doubtfulCues = s.cues.filter { it.doubt.isNotEmpty() }
   if(doubtfulCues.isNotEmpty()) OutlinedButton(onClick={ refineFor=doubtfulCues },modifier=Modifier.fillMaxWidth()) { Text("تحسين المشكوك فيها بنموذج أكبر (${doubtfulCues.size})") }
  }
  if(reading && !s.running && hardToRead>0) OutlinedButton(onClick={ readingFix=Readability.fix(s.cues,s.options.maxChars,lines,Readability.language(s.options),s.options.netflixLines) },modifier=Modifier.fillMaxWidth()) { Text("إصلاح التوقيت ($hardToRead)") }
  if(reading && !s.running && s.cues.isNotEmpty() && s.uri!=null) OutlinedButton(onClick={ shotsFor=s.uri },modifier=Modifier.fillMaxWidth()) { Text("ضبط التوقيت على تغيّر اللقطات") }
  shotsFor?.let { uri -> ShotsDialog(uri, s) { shotsFor=null } }
  readingFix?.let { plan -> AlertDialog(onDismissRequest={readingFix=null},title={Text("إصلاح توقيت القراءة")},
   text={ Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
    if(plan.changes==0) Text("ما فيه شي يمديني أصلحه تلقائياً: المشاكل الباقية تحتاج تعديل يدوي (مثلاً كلام سريع ما بعده صمت).")
    else {
     if(plan.extended>0) Text("• ${plan.extended} سطر قصير أو سريع يبقى أطول على الشاشة (في الصمت اللي بعده فقط)")
     if(plan.gapped>0) Text("• ${plan.gapped} سطر لاصق باللي بعده ينفصل عنه بفاصل صغير")
     if(plan.split>0) Text("• ${plan.split} سطر أطول من 7 ثوانٍ ينقسم عند أقرب وقفة")
     if(plan.reflowed>0) Text("• ${plan.reflowed} سطر أطول من حد لغته يتوزع على سطرين")
     Text("الكلمات ما تتغير، والتوقيت فقط. تقدر تتراجع بـ ↶.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
   } },
   confirmButton={ if(plan.changes>0) TextButton(onClick={ readingFix=null; Sessions.fixReadability(s.options.maxChars,lines)
    val left=Readability.issues(Sessions.state.value.cues,s.options.maxChars,Readability.language(s.options)).size
    Toast.makeText(context,"أُصلح التوقيت"+(if(left>0) " · باقي $left تحتاج نظرة" else "")+" · ↶ للتراجع",Toast.LENGTH_SHORT).show() }) { Text("إصلاح") } },
   dismissButton={ TextButton(onClick={readingFix=null}) { Text(if(plan.changes>0) "إلغاء" else "حسناً") } }) }
  if(hasLong) OutlinedButton(onClick={ val added=Sessions.splitLong(limit,lines); Toast.makeText(context,"أُعيد ترتيب الأسطر · +$added مقطع",Toast.LENGTH_SHORT).show() },modifier=Modifier.fillMaxWidth()) {
   Text("ترتيب الجمل الطويلة (${if(lines==2) "سطران" else "سطر"} × $limit حرف)")
  }
  if(hasCues) CueList(s,Modifier.weight(1f),editable=true,query=if(searching) query.trim() else "",reviewOnly=reviewing,overlapOnly=overlaps,aiOnly=corrected,readingOnly=reading,onSelect=onPlayCue,onRefine={ refineFor=listOf(it) })
 }
 if(confirmStart) AlertDialog(onDismissRequest={confirmStart=false},title={Text("استبدال الترجمة الحالية؟")},text={Text("احفظ ملف SRT أولاً إن أردت الاحتفاظ بتعديلاتك.")},confirmButton={TextButton(onClick={confirmStart=false;start(context,permission)}){Text("تفريغ من جديد")}},dismissButton={TextButton(onClick={confirmStart=false}){Text("إبقاء التعديلات")}})
 if(showProjects) ProjectsDialog(s,onDismiss={showProjects=false},onNew={ showProjects=false; picker.launch(arrayOf("video/*","audio/*")) })
 if(shiftDialog) ShiftDialog(onDismiss={shiftDialog=false})
}

private fun startProblem(s: StudioState): String? = when {
 Assistant.state.value.running -> "انتظر انتهاء المساعد الذكي"
 s.uri==null -> "اختر ملف فيديو أو صوت"
 s.selectedModel.isBlank() -> "حمّل نموذجاً من تبويب النماذج"
 s.selectedModel !in Models.files.value -> "النموذج المختار غير مثبت"
 Models.isEnglishOnly(s.selectedModel) && s.options.language !in setOf("auto","multi","en") -> "هذا النموذج إنجليزي فقط · اختر نموذجاً متعدد اللغات"
 Models.isParakeet(s.selectedModel) && s.options.language !in Models.parakeetLanguages + setOf("auto","multi") -> "Parakeet ما يدعم ${languageName(s.options.language)} · اختر نموذج Whisper"
 else -> null
}

private suspend fun selectMedia(context: Context, uri: Uri) {
 val name = withContext(Dispatchers.IO) {
  runCatching {
   context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    ?.use { if (it.moveToFirst()) it.getString(0) else null }
  }.getOrNull() ?: "ملف مختار"
 }
 val current = Sessions.state.value
 // Same file and nothing transcribed yet: just keep the project.
 if (current.cues.isEmpty() && (current.uri == null || current.uri == uri.toString())) Sessions.update { if (it.running) it else it.copy(uri = uri.toString(), name = name, status = "جاهز للتفريغ") }
 else Sessions.newProject(uri.toString(), name)
}
/** [region]: [ranges] is one stretch picked on the timeline, with its own [boost] / [noise].
 * [bench]: speed test of every installed model. */
private fun start(context: Context, permission: ActivityResultLauncher<String>?, resume: Boolean = false, ranges: LongArray? = null, model: String? = null, speakers: Boolean = false, voices: Boolean = false,
                  region: Boolean = false, boost: Boolean = true, noise: Int = 0, bench: Boolean = false, diagnose: Boolean = false,
                  focus: String? = null, keep: LongArray? = null, benchmarkSuite: Boolean = false, missedBatch: Boolean = false) {
 if (ranges == null && !speakers && !voices && !bench) startProblem(Sessions.state.value)?.let { problem -> Sessions.update { it.copy(status = problem) }; return }
 if (Assistant.state.value.running) { Sessions.update { it.copy(status = "انتظر انتهاء المساعد الذكي") }; return }
 val intent = Intent(context, TranscriptionService::class.java).putExtra(TranscriptionService.EXTRA_RESUME, resume).putExtra(TranscriptionService.EXTRA_SPEAKERS, speakers).putExtra(TranscriptionService.EXTRA_VOICES, voices)
  .putExtra(TranscriptionService.EXTRA_BENCH, bench).putExtra("benchmarkSuite",benchmarkSuite)
 if (ranges != null && model != null) intent.putExtra(TranscriptionService.EXTRA_RANGES, ranges).putExtra(TranscriptionService.EXTRA_MODEL, model)
  .putExtra(TranscriptionService.EXTRA_REGION, region).putExtra(TranscriptionService.EXTRA_BOOST, boost).putExtra(TranscriptionService.EXTRA_NOISE, noise)
  .putExtra(TranscriptionService.EXTRA_DIAGNOSE, diagnose).putExtra(TranscriptionService.EXTRA_MISSED_BATCH, missedBatch)
 if (focus != null && keep != null) intent.putExtra(TranscriptionService.EXTRA_FOCUS, focus).putExtra(TranscriptionService.EXTRA_KEEP, keep)
 runCatching { ContextCompat.startForegroundService(context, intent) }
  .onSuccess {
   if (Build.VERSION.SDK_INT >= 33 &&
       ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
    permission?.launch(Manifest.permission.POST_NOTIFICATIONS)
   }
  }
  .onFailure { error -> Sessions.update { it.copy(status = "تعذّر البدء: ${error.message.orEmpty()}") } }
}
private enum class ExportFormat(val label: String, val extension: String, val mime: String) {
 Srt("SRT", "srt", "application/x-subrip"),
 Vtt("VTT · للويب ويوتيوب", "vtt", "text/vtt"),
 Ass("ASS · بالشكل والمكان", "ass", "text/x-ssa"),
 Txt("TXT · نص فقط", "txt", "text/plain"),
 Pdf("PDF · مستند بالتوقيتات", "pdf", "application/pdf");
 fun write(cues: List<Cue>, title: String, out: java.io.OutputStream) {
  val state = Sessions.state.value
  val o = state.options
  // Voices as chosen in the settings: dialogue dashes or names.
  val shown = Speakers.present(cues, o.speakerStyle, state.speakers)
  when(this) {
   Pdf -> Exporters.pdf(if (cues.any { it.speaker >= 0 }) Speakers.present(cues, Speakers.STYLE_NAMES, state.speakers) else cues, title, out)
   else -> out.bufferedWriter(Charsets.UTF_8).let { w -> w.write(when(this) {
    Srt -> com.whisperstudio.Srt.render(shown); Vtt -> com.whisperstudio.Srt.renderVtt(shown)
    Ass -> Exporters.ass(shown, o, if (o.speakerColors) state.speakers else null, cues.associate { it.id to it.text }); else -> plainText(cues, state.speakers, o) }); w.flush() }
  }
 }
}
/** Transcript text: a paragraph per voice with names when speakers are known. */
private fun plainText(cues: List<Cue>, speakers: List<Speaker>, o: Options) =
 if (o.speakerStyle != Speakers.STYLE_NONE && cues.any { it.speaker >= 0 }) Speakers.transcript(cues, speakers) else Srt.renderText(cues)
private fun export(context: Context,cues: List<Cue>,source: String,format: ExportFormat): Pair<String,Uri> {
 val base=source.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}._-]"),"_").take(80).ifBlank { "subtitles" }
 val name="$base-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.${format.extension}"
 val resolver=context.contentResolver
 val uri=resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply {
  put(MediaStore.Downloads.DISPLAY_NAME,name); put(MediaStore.Downloads.MIME_TYPE,format.mime); put(MediaStore.Downloads.RELATIVE_PATH,"Download/WhisperStudioLab"); put(MediaStore.Downloads.IS_PENDING,1)
 })?:error("Cannot create subtitle file")
 try {
  resolver.openOutputStream(uri)?.use { format.write(cues, source, it) }?:error("Cannot write subtitle file")
  resolver.update(uri,ContentValues().apply { put(MediaStore.Downloads.IS_PENDING,0) },null,null)
 } catch(e: Exception) { resolver.delete(uri,null,null); throw e }
 return name to uri
}

// ───────────────────────── Projects, refining, timing ─────────────────────────

@Composable private fun ProjectsDialog(s: StudioState, onDismiss: ()->Unit, onNew: ()->Unit) {
 val context = LocalContext.current
 val projects by Sessions.projects.collectAsStateWithLifecycle()
 val burn by Burns.state.collectAsStateWithLifecycle()
 val assistant by Assistant.state.collectAsStateWithLifecycle()
 val busy = s.running || burn.running || assistant.running
 var selecting by remember { mutableStateOf(false) }
 var selected by remember { mutableStateOf(emptySet<String>()) }
 var confirm by remember { mutableStateOf<Set<String>?>(null) }
 val format = remember { java.text.SimpleDateFormat("yyyy/MM/dd HH:mm", java.util.Locale.US) }
 AlertDialog(onDismissRequest=onDismiss,title={
  Row(verticalAlignment=Alignment.CenterVertically) {
   Text("المشاريع",modifier=Modifier.weight(1f))
   if(projects.size>1) TextButton(onClick={ selecting=!selecting; selected=emptySet() }) { Text(if(selecting) "إلغاء التحديد" else "تحديد") }
  }
 },text={
  Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
   if(s.uri!=null && !selecting) OutlinedButton(enabled=!busy,onClick={ if(Sessions.closeProject()) onDismiss() },modifier=Modifier.fillMaxWidth()) { Text("إغلاق المشروع المفتوح") }
   LazyColumn(Modifier.heightIn(max=420.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
    if(projects.isEmpty()) item { Text("لا توجد مشاريع محفوظة بعد.",style=MaterialTheme.typography.bodySmall) }
    items(projects,key={it.id}) { p ->
     val current = p.id==s.project
     val locked = current && busy
     val checked = p.id in selected
     Surface(shape=MaterialTheme.shapes.medium,color=if(current) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
      modifier=Modifier.fillMaxWidth().clickable(enabled=if(selecting) !locked else !current && !busy) {
       if(selecting) selected = if(checked) selected-p.id else selected+p.id else { Sessions.openProject(p.id); onDismiss() } }) {
      Row(Modifier.padding(10.dp),verticalAlignment=Alignment.CenterVertically) {
       if(selecting) Checkbox(checked=checked,onCheckedChange=null,enabled=!locked,modifier=Modifier.padding(end=8.dp))
       Column(Modifier.weight(1f)) {
        Text(p.name.ifBlank { "بدون اسم" },maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
        Text("${p.cues} مقطع · ${format.format(java.util.Date(p.updated))}"+(if(current) " · المفتوح الآن" else ""),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
       }
       if(!selecting) TextButton(enabled=!locked,onClick={ confirm=setOf(p.id) }) { Text("حذف",color=if(locked) Color.Unspecified else MaterialTheme.colorScheme.error) }
      }
     }
    }
   }
   if(selecting) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
    OutlinedButton(onClick={ selected=projects.filterNot { it.id==s.project && busy }.map { it.id }.toSet() },modifier=Modifier.weight(1f)) { Text("تحديد الكل") }
    Button(enabled=selected.isNotEmpty(),onClick={ confirm=selected },colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error),modifier=Modifier.weight(1f)) { Text("حذف · ${selected.size}") }
   }
  }
 },confirmButton={TextButton(enabled=!s.running,onClick=onNew){Text("مشروع جديد من ملف")}},dismissButton={TextButton(onClick=onDismiss){Text("إغلاق")}})
 confirm?.let { ids ->
  val names = projects.filter { it.id in ids }
  AlertDialog(onDismissRequest={confirm=null},title={Text(if(ids.size==1) "حذف المشروع؟" else "حذف ${ids.size} مشروع؟")},
   text={Text((if(ids.size==1) "«${names.firstOrNull()?.name.orEmpty()}»\n" else "")+
    (if(s.project in ids) "المشروع المفتوح بينها، فيُقفل ويرجع التطبيق فاضياً.\n" else "")+
    "تُحذف الترجمة والتعديلات من التطبيق. الفيديو نفسه في جوالك لا يُحذف.")},
   confirmButton={TextButton(onClick={
    if(Sessions.deleteProjects(ids)) { Toast.makeText(context,if(ids.size==1) "حُذف المشروع" else "حُذف ${ids.size} مشروع",Toast.LENGTH_SHORT).show(); selected=selected-ids; if(selected.isEmpty()) selecting=false }
    confirm=null }){Text("حذف",color=MaterialTheme.colorScheme.error)}},
   dismissButton={TextButton(onClick={confirm=null}){Text("إلغاء")}})
 }
}

/** Ranges to re-transcribe for these cues, with a little context on each side. */

/** Pick a model (and how many of the most doubtful cues) to re-transcribe; each changed
 * stretch comes back as a suggestion to accept or reject. */
@Composable private fun RefineDialog(s: StudioState, cues: List<Cue>, onDismiss: ()->Unit, onStart: (String, List<Cue>)->Unit) {
 val context = LocalContext.current
 val files by Models.files.collectAsStateWithLifecycle()
 val sized = remember(files) { files.map { it to java.io.File(Models.directory, it).length() }.sortedByDescending { it.second } }
 var choice by remember { mutableStateOf(
  listOf("ggml-large-v3-turbo-q8_0.bin","ggml-large-v3-turbo-q5_0.bin").firstOrNull { it in files && it != s.selectedModel }
   ?: sized.firstOrNull { it.first != s.selectedModel }?.first ?: sized.firstOrNull()?.first) }
 val ordered = remember(cues) { Refine.worstFirst(cues) }
 val counts = remember(cues) { listOf(30, 60).filter { it < cues.size } + cues.size }
 var count by remember(cues) { mutableIntStateOf(counts.first()) }
 val chosen = remember(ordered, count) { ordered.take(count) }
 val stretches = remember(chosen) { Refine.ranges(chosen) }
 val audioMs = remember(stretches) { (0 until stretches.size / 2).sumOf { stretches[2 * it + 1] - stretches[2 * it] } }
 val rate = choice?.let { context.getSharedPreferences("service", Context.MODE_PRIVATE).getFloat("refine_rate_$it", 0f) } ?: 0f
 fun note(f: String) = when {
  f.contains("large-v3-turbo") -> "موصى به: دقة Large بسرعة أعلى"
  f.contains("large-v3-q") || f == "ggml-large-v3.bin" -> "أدق قليلاً، وأبطأ من Turbo بثلاث إلى خمس مرات"
  f.contains("medium") -> "أبطأ من Turbo وأقل دقة منه غالباً"
  else -> ""
 }
 AlertDialog(onDismissRequest=onDismiss,title={Text("تحسين بنموذج أكبر")},text={
  Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(4.dp)) {
   if(counts.size>1) {
    Text("المقاطع",style=MaterialTheme.typography.bodyMedium)
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
     counts.forEach { n -> FilterChip(selected=count==n,onClick={count=n},label={Text(if(n==cues.size) "الكل · $n" else "الأكثر شكاً · $n")}) }
    }
   }
   Hint("${chosen.size} مقطع في ${stretches.size/2} جزء · ${Models.duration(audioMs/1000)} من الصوت" +
    (if(rate>0f) " · المدة المتوقعة ≈ ${Models.duration((audioMs*rate/1000).toLong())}" else " · يظهر الوقت المتبقي بعد البدء"))
   Text("النموذج",style=MaterialTheme.typography.bodyMedium,modifier=Modifier.padding(top=6.dp))
   sized.forEach { (f, bytes) ->
    Row(Modifier.fillMaxWidth().clickable { choice=f }.padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically) {
     RadioButton(selected=choice==f,onClick=null)
     Column(Modifier.padding(start=8.dp)) {
      Text(Models.label(f),style=MaterialTheme.typography.bodyMedium)
      Text(listOf("${bytes/1048576} MB", if(f==s.selectedModel) "المستخدم في التفريغ" else "", note(f)).filter { it.isNotEmpty() }.joinToString(" · "),
       style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
     }
    }
   }
   if(files.none { it.contains("large-v3-turbo") }) Hint("للأفضل نزّل Large v3 Turbo Q8 من تبويب النماذج: دقة Large بسرعة أعلى بكثير من Large v3 الكامل.")
   Hint("كل جزء يتغير يظهر اقتراحاً تقبله أو ترفضه، أول بأول، ولو أوقفته يبقى ما خلص.")
  }
 },confirmButton={TextButton(enabled=choice!=null && !s.running,onClick={ choice?.let { onStart(it, chosen) } }){Text("ابدأ التحسين")}},dismissButton={TextButton(onClick=onDismiss){Text("إلغاء")}})
}

/** Move every cue earlier or later, e.g. when an imported translation is out of sync. */
@Composable private fun ShiftDialog(onDismiss: ()->Unit) {
 var total by remember { mutableLongStateOf(0L) }
 AlertDialog(onDismissRequest=onDismiss,title={Text("ضبط توقيت الترجمة كلها")},text={
  Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
   Text((if(total>=0) "+" else "−")+String.format(java.util.Locale.US,"%.1f ث",kotlin.math.abs(total)/1000.0),style=MaterialTheme.typography.headlineSmall)
   Hint("موجب: الترجمة تتأخر. سالب: تتقدم. يمكن التراجع بـ «↶».")
   CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
    Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
     listOf(-1000L to "−1s",-100L to "−0.1",100L to "+0.1",1000L to "+1s").forEach { (d,label) ->
      OutlinedButton(onClick={ total+=d },contentPadding=PaddingValues(horizontal=8.dp)) { Text(label) }
     }
    }
   }
  }
 },confirmButton={TextButton(enabled=total!=0L,onClick={ Sessions.shift(total); onDismiss() }){Text("تطبيق")}},dismissButton={TextButton(onClick=onDismiss){Text("إلغاء")}})
}

// ───────────────────────── Watch ─────────────────────────

private object Playback {
 val position = kotlinx.coroutines.flow.MutableStateFlow(0L)
 val speed = kotlinx.coroutines.flow.MutableStateFlow(1f)
 /** Repeat the cue under the playhead. */
 val loop = kotlinx.coroutines.flow.MutableStateFlow(false)
 /** Waveform timeline under the player. */
 val timeline = kotlinx.coroutines.flow.MutableStateFlow(true)
 var seek: ((Long) -> Unit)? = null
 /** Seek and play. */
 var playAt: ((Long) -> Unit)? = null
 var pause: (() -> Unit)? = null
 /** Quick review: this stretch (start, end ms) plays over and over. */
 val hold = kotlinx.coroutines.flow.MutableStateFlow<Pair<Long, Long>?>(null)
 /** Requested from another tab before the player exists. */
 var pendingSeek: Long? = null
 /** Stretch picked to transcribe on its own (start, end ms). */
 val region = kotlinx.coroutines.flow.MutableStateFlow<Pair<Long, Long>?>(null)
 /** Start of a stretch being marked while watching; its end comes with the next tap. */
 val marking = kotlinx.coroutines.flow.MutableStateFlow<Long?>(null)
}
/** Drag id of the picked stretch's edges (cue ids are UUIDs). */
private const val REGION = "region"

private class CueTimeline(private val cues: List<Cue>) {
 private val latestEnd = LongArray(cues.size)
 init {
  var end = 0L
  for (index in cues.indices) {
   end = maxOf(end, cues[index].endMs)
   latestEnd[index] = end
  }
 }
 fun activeAt(position: Long): List<Cue> {
  var low = 0
  var high = cues.size
  while (low < high) {
   val middle = (low + high) / 2
   if (cues[middle].startMs <= position) low = middle + 1 else high = middle
  }
  var first = low
  while (first > 0 && latestEnd[first - 1] > position) first--
  if (first == low) return emptyList()
  return (first until low).map(cues::get).filter { it.endMs > position }
 }
 fun textAt(position: Long): String = activeAt(position).joinToString("\n") { it.text }
 /** Index of the last cue that has started, or -1. */
 fun indexAt(position: Long): Int {
  var low = 0; var high = cues.size
  while (low < high) { val m = (low + high) / 2; if (cues[m].startMs <= position) low = m + 1 else high = m }
  return low - 1
 }
}

@Composable private fun WatchScreen(s: StudioState, modifier: Modifier, onOpen: ()->Unit, onBurn: ()->Unit) {
 if (s.uri == null) {
  Column(modifier.padding(24.dp),verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally) {
   Text("لا يوجد ملف للمشاهدة",style=MaterialTheme.typography.titleMedium)
   Spacer(Modifier.height(8.dp))
   Button(onClick=onOpen) { Text("اختر ملفاً من تبويب التفريغ") }
  }
  return
 }
 // Tools between the player and the transcript fold away (drag the handle up, or tap it)
 // so the live transcript gets the screen; drag down to bring them back.
 var tools by rememberSaveable { mutableStateOf(true) }
 var suggestionsDialog by remember { mutableStateOf(false) }
 if (suggestionsDialog) SuggestionsDialog(s, onDismiss = { suggestionsDialog = false }, onPlay = { suggestionsDialog = false; Playback.seek?.invoke(it) })
 // Quick review: each doubtful line in turn, on repeat, to confirm, fix or skip.
 var quickId by remember { mutableStateOf<String?>(null) }
 var missedAt by remember { mutableStateOf<Missed?>(null) }
 val doubtfulCues = remember(s.cues) { s.cues.filter { it.doubt.isNotEmpty() } }
 val quickCue = quickId?.let { id -> s.cues.firstOrNull { it.id == id } }
 val context = LocalContext.current
 fun review(c: Cue?) {
  quickId = c?.id
  if (c == null) { Playback.hold.value = null; Playback.pause?.invoke(); return }
  missedAt = null
  val from = (c.startMs - 200).coerceAtLeast(0)
  Playback.hold.value = from to c.endMs + 200
  Playback.playAt?.invoke(from)
 }
 fun nextAfter(c: Cue) = doubtfulCues.firstOrNull { it.id != c.id && (it.startMs > c.startMs || (it.startMs == c.startMs && s.cues.indexOf(it) > s.cues.indexOf(c))) }
 fun advance(c: Cue) { val next = nextAfter(c); review(next); if (next == null) Toast.makeText(context, "خلصت المراجعة السريعة", Toast.LENGTH_SHORT).show() }
 // «كلام ممكن ضايع»: stretches where Silero heard speech that got no words, listened to one by
 // one on repeat; the user sends a stretch to be transcribed (a suggestion) or drops it.
 val missed = remember(s.missed, s.cues) { s.missed.filter { m -> !Missing.covered(m, s.cues) } }
 val batchMissed = remember(missed, s.suggestions) {
  missed.filterNot { m -> s.suggestions.any { it.isRange && it.start <= m.startMs && it.end >= m.endMs } }
 }
 val batchStatus = s.status.startsWith(TranscriptionService.MISSED_BATCH_LABEL)
 val canTranscribeAll = !s.running && s.selectedModel.isNotBlank() && batchMissed.isNotEmpty()
 // The main model (even boosted) already failed on this stretch once (that is why it is here).
 // A genuinely different, installed model is a real second opinion; the same one rarely helps twice.
 // That pick is automatic; "فرّغ الكل" lets the user override it by hand, model stays until changed.
 // Only one that stays silent where nobody talks (Whisper writes a sentence over almost every such
 // stretch); without it the main model, which hears more on its own stretch than in the full run.
 val missedRetryModel = Models.smartModel(s.options, s.selectedModel)?.takeIf(SecondReader::readsSilence) ?: s.selectedModel
 val missedFiles by Models.files.collectAsStateWithLifecycle()
 var missedModelChoice by remember { mutableStateOf<String?>(null) }
 val missedModel = missedModelChoice?.takeIf { it in missedFiles } ?: missedRetryModel
 val missedNow = missedAt?.takeIf { it in missed }
 fun listen(m: Missed?) {
  missedAt = m
  if (m == null) { Playback.hold.value = null; Playback.pause?.invoke(); return }
  quickId = null
  val from = (m.startMs - Missing.CONTEXT_MS).coerceAtLeast(0)
  Playback.hold.value = from to m.endMs + Missing.CONTEXT_MS
  Playback.playAt?.invoke(from)
 }
 fun transcribeAllMissed() {
  if (!canTranscribeAll) return
  val ranges = Refine.missedRanges(batchMissed, s.cues, Missing.CONTEXT_MS)
  listen(null)
  tools = true
  start(context, null, ranges = ranges, model = missedModel, region = true, boost = true, noise = s.options.noise, missedBatch = true)
 }
 fun missedAfter(m: Missed) = missed.firstOrNull { it != m && it.startMs >= m.startMs }
 fun nextMissed(m: Missed) { val next = missedAfter(m); listen(next); if (next == null) Toast.makeText(context, "خلصت الأماكن المشكوك فيها", Toast.LENGTH_SHORT).show() }
 // The line went away (deleted, undone, a new transcription): stop.
 LaunchedEffect(quickId, quickCue == null) { if (quickId != null && quickCue == null) { Playback.hold.value = null; quickId = null } }
 DisposableEffect(Unit) { onDispose { Playback.hold.value = null } }
 var quickEditing by remember { mutableStateOf<Cue?>(null) }
 quickEditing?.let { c -> CueEditor(c,s.speakers,onDismiss={ quickEditing=null; review(c) },
  // Saved: the line was looked at, so its doubt marks go (one undo step); it plays again to check.
  onSave={ val r=it.copy(doubt=emptyList()); Sessions.edit(r); quickEditing=null; review(r) },
  onDelete={ val next=nextAfter(c); Sessions.delete(c.id); quickEditing=null; review(next) },onMerge={Sessions.merge(c.id);quickEditing=null},canMerge=s.cues.lastOrNull()?.id!=c.id) }
 Column(modifier) {
  // Everything above the cue list scrolls together, capped well short of the full screen, so
  // no combination of player + cards + tools can ever push the handle or the cue list off
  // screen or under the bottom bar — it scrolls instead. The cue list below always keeps real
  // room of its own.
  val topMax = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.70f).dp
  Column(Modifier.heightIn(max = topMax).verticalScroll(rememberScrollState())) {
  MediaPlayer(s)
  RegionBar(s)
  if (missedNow != null && quickCue == null) MissedCard(s, missedNow, left = missed.size, onAgain = { listen(missedNow) },
   onTranscribe = {
    // A little context each side; cues it would cut are re-read whole (as a picked stretch).
    val (from, to) = Refine.cover(s.cues, (missedNow.startMs - Missing.CONTEXT_MS).coerceAtLeast(0), missedNow.endMs + Missing.CONTEXT_MS)
    val next = missedAfter(missedNow)
    Sessions.dropMissed(missedNow)
    start(context, null, ranges = longArrayOf(from, to), model = missedModel, region = true, boost = true, noise = s.options.noise)
    Toast.makeText(context, "يتفرّغ الجزء · النتيجة تطلع اقتراح تراجعه", Toast.LENGTH_SHORT).show()
    listen(next) },
   onDrop = { val next = missedAfter(missedNow); Sessions.dropMissed(missedNow); listen(next) },
   onNext = { nextMissed(missedNow) }, onClose = { listen(null) },
   onTranscribeAll = if (canTranscribeAll) ::transcribeAllMissed else null)
  if (quickCue != null) QuickReviewCard(s, quickCue, left = doubtfulCues.size, onAgain = { review(quickCue) }, onRight = { Sessions.confirm(quickCue.id); advance(quickCue) },
   onEdit = { Playback.pause?.invoke(); quickEditing = quickCue }, onNext = { advance(quickCue) }, onClose = { review(null) },
   onAsk = { model, extraBefore, extraAfter ->
    // A second of context on each side; the seconds the user added are read and taken too.
    val keep = longArrayOf((quickCue.startMs - extraBefore).coerceAtLeast(0), quickCue.endMs + extraAfter)
    val read = longArrayOf((keep[0] - QuickAsk.CONTEXT_MS).coerceAtLeast(0), keep[1] + QuickAsk.CONTEXT_MS)
    QuickAsk.state.value = QuickAsk.Ask(quickCue.id, Models.label(model))
    Sessions.update { it.copy(options = it.options.copy(quickModel = model)) }
    start(context, null, ranges = read, model = model, focus = quickCue.id, keep = keep) },
   onTake = { merge, answer ->
    val a = answer?.takeIf { it.cueId == quickCue.id && !it.running && it.after != null }
    val next = if (merge < 0) nextAfter(quickCue) else null
    val ok = if (a != null) Sessions.reviewed(quickCue.id, a.before, a.after, a.start, a.end, a.times, merge)
     else Sessions.reviewed(quickCue.id, quickCue.text, null, quickCue.startMs, quickCue.endMs, emptyList(), merge)
    if (!ok) Toast.makeText(context, if (merge != 0) "ما فيه سطر بهالجهة" else "السطر تغيّر بعد القراءة · اسأل مرة ثانية", Toast.LENGTH_SHORT).show()
    else {
     QuickAsk.state.value = null
     Toast.makeText(context, (if (merge < 0) "اندمج مع السابق" else if (merge > 0) "اندمج مع التالي" else "تم") + " · ↶ للتراجع", Toast.LENGTH_SHORT).show()
     // Merged into the line before: this line is gone, go on to the next doubtful one.
     if (merge < 0) review(next) else Sessions.state.value.cues.firstOrNull { it.id == quickCue.id }?.let { review(it) }
    }
   },
   onKeep = { QuickAsk.state.value = null })
  androidx.compose.animation.AnimatedVisibility(visible=tools && quickCue == null && missedNow == null) {
   Column {
    // This whole block is already inside the scrollable top section above, so nothing here
    // needs its own height cap: it only ever adds to what can scroll, never pushes anything
    // off screen.
    PlaybackTools(s, onBurn)
    val showTimeline by Playback.timeline.collectAsStateWithLifecycle()
    if (showTimeline) WaveTimeline(s)
    // A picked stretch (or a refinement) finished: review it right here.
    if (batchStatus) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
     Text(s.status, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
     if (s.running) TextButton(onClick = { context.startService(Intent(context, TranscriptionService::class.java).setAction(TranscriptionService.ACTION_CANCEL)) }) { Text("إيقاف") }
    } else if (s.running && s.progress < 100) Text(s.status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
     maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 16.dp))
    if ((!s.running || s.progress == 100 && !batchStatus) && s.suggestions.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
     Text("اقتراحات بانتظار مراجعتك · ${s.suggestions.size}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
     TextButton(onClick = { suggestionsDialog = true }) { Text("مراجعة") }
    }
    if (doubtfulCues.isNotEmpty() && !s.running) OutlinedButton(onClick = { review(doubtfulCues.firstOrNull { it.startMs >= Playback.position.value - 500 } ?: doubtfulCues.first()) },
     modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) { Text("مراجعة سريعة للمشكوك فيه · ${doubtfulCues.size}") }
    if (missed.isNotEmpty() && !s.running) Column(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
     OutlinedButton(onClick = { listen(missed.firstOrNull { it.startMs >= Playback.position.value - 500 } ?: missed.first()) },
      modifier = Modifier.fillMaxWidth()) { Text("مقاطع تحتاج سماعك · ${missed.size}") }
     Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
      var missedPick by remember { mutableStateOf(false) }
      val missedSorted = remember(missedFiles) { missedFiles.sortedByDescending { java.io.File(Models.directory, it).length() } }
      Box(Modifier.weight(1f)) {
       AssistChip(onClick = { missedPick = true }, label = { Text((missedModelChoice?.let { Models.label(it) } ?: "تلقائي") + " ▾", maxLines = 1, overflow = TextOverflow.Ellipsis) })
       DropdownMenu(expanded = missedPick, onDismissRequest = { missedPick = false }) {
        DropdownMenuItem(text = { Text("تلقائي · ثاني نموذج مثبت") }, onClick = { missedModelChoice = null; missedPick = false })
        missedSorted.forEach { f -> DropdownMenuItem(text = { Text(Models.label(f) + if (f == s.selectedModel) " · نموذج التفريغ" else "") }, onClick = { missedModelChoice = f; missedPick = false }) }
       }
      }
      Button(enabled = canTranscribeAll, onClick = ::transcribeAllMissed) { Text("فرّغ الكل") }
     }
    }
   }
  }
  } // end of the scrollable top section
  var pulled by remember { mutableFloatStateOf(0f) }
  Surface(color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.fillMaxWidth()
   .pointerInput(Unit) {
    detectVerticalDragGestures(onDragStart={ pulled=0f }, onDragEnd={
     if(pulled < -24.dp.toPx()) tools=false else if(pulled > 24.dp.toPx()) tools=true
     pulled=0f
    }) { change, dy -> change.consume(); pulled += dy }
   }
   .clickable { tools=!tools }) {
   Column(Modifier.padding(vertical=6.dp),horizontalAlignment=Alignment.CenterHorizontally) {
    Box(Modifier.size(width=40.dp,height=4.dp).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha=0.5f),RoundedCornerShape(2.dp)))
    Row(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
     Text("التفريغ · ${s.cues.size}"+(if(s.running) " · يُكتب الآن ${s.progress}%" else ""),style=MaterialTheme.typography.labelLarge,modifier=Modifier.weight(1f))
     Text(if(tools) "اسحب للأعلى لتكبيره ▴" else "اسحب للأسفل للأدوات ▾",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
   }
  }
  if(s.cues.isEmpty()) Text(if(s.running) "تظهر المقاطع هنا أولاً بأول…" else "لا توجد ترجمة بعد · ابدأ التفريغ من التبويب الأول",
   modifier=Modifier.padding(16.dp).fillMaxWidth(),style=MaterialTheme.typography.bodyMedium,textAlign=TextAlign.Center,color=MaterialTheme.colorScheme.onSurfaceVariant)
  else CueList(s,Modifier.weight(1f).padding(horizontal=12.dp),editable=false,follow=true,onSelect={ Playback.seek?.invoke(it) })
 }
}

/** Where speech got no words: [covered] when the transcript now has a line over most of it. */
private object Missing {
 const val CONTEXT_MS = 500L
 fun covered(m: Missed, cues: List<Cue>): Boolean {
  val span = (m.endMs - m.startMs).coerceAtLeast(1)
  val inside = cues.sumOf { c -> (minOf(c.endMs, m.endMs) - maxOf(c.startMs, m.startMs)).coerceAtLeast(0) }
  return inside * 2 > span
 }
 fun sureLabel(sure: Int) = when { sure >= 67 -> "Silero متأكد إنه كلام"; sure >= 34 -> "Silero يرجّح إنه كلام"; else -> "صوت أعلى من الخلفية · ممكن كلام وممكن لا" }
}

/** One stretch where speech may have been missed: it plays on repeat (half a second of context
 * each side). Transcribing it sends it as a picked stretch (careful decode, whisper boost); the
 * result comes back as a suggestion. Nothing is written without the user. */
@Composable private fun MissedCard(s: StudioState, m: Missed, left: Int, onAgain: ()->Unit, onTranscribe: ()->Unit, onDrop: ()->Unit, onNext: ()->Unit, onClose: ()->Unit, onTranscribeAll: (()->Unit)?) {
 val pad = PaddingValues(horizontal = 4.dp)
 Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
  Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
   Row(verticalAlignment = Alignment.CenterVertically) {
    Text("كلام ممكن ضايع · باقي $left · ${range(m.startMs, m.endMs)}", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
    TextButton(onClick = onClose) { Text("إنهاء") }
   }
   Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    LinearProgressIndicator(progress = { m.sure / 100f }, modifier = Modifier.weight(1f))
    Text(Missing.sureLabel(m.sure), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
   }
   Text("المقطع يعيد نفسه. إذا سمعت كلام، اضغط «فرّغه» ويطلع لك اقتراح تراجعه. وإذا ما فيه كلام، اضغط «ما فيه كلام».",
    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
   Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    OutlinedButton(onClick = onAgain, contentPadding = pad, modifier = Modifier.weight(0.7f)) { Text("↺") }
    Button(enabled = !s.running && s.selectedModel.isNotBlank(), onClick = onTranscribe, contentPadding = pad, modifier = Modifier.weight(1f)) { Text("فرّغه") }
    OutlinedButton(onClick = onDrop, contentPadding = pad, modifier = Modifier.weight(1.2f)) { Text("ما فيه كلام") }
    OutlinedButton(onClick = onNext, contentPadding = pad, modifier = Modifier.weight(1f)) { Text("التالي") }
   }
   if (onTranscribeAll != null) TextButton(onClick = onTranscribeAll) { Text("فرّغ الكل للمراجعة") }
  }
 }
}

/** One doubtful line under review: it plays on repeat while the user decides. It can be read
 * again with a model the user picks (a second of context on each side, plus any seconds added
 * before or after), and taken as is, or joined to the line before or after. */
@Composable private fun QuickReviewCard(s: StudioState, c: Cue, left: Int, onAgain: ()->Unit, onRight: ()->Unit, onEdit: ()->Unit, onNext: ()->Unit, onClose: ()->Unit,
                                        onAsk: (model: String, extraBefore: Long, extraAfter: Long)->Unit, onTake: (merge: Int, answer: QuickAsk.Ask?)->Unit, onKeep: ()->Unit) {
 val files by Models.files.collectAsStateWithLifecycle()
 val ask by QuickAsk.state.collectAsStateWithLifecycle()
 val mine = ask?.takeIf { it.cueId == c.id }
 // The answer word by word: each change can be taken or left (all taken at first).
 val segments = remember(mine) { if (mine?.after != null) Refine.segments(Speakers.words(mine.before), Speakers.words(mine.after)) else emptyList() }
 val chosen = remember(segments) { mutableStateListOf(*Array(segments.size) { true }) }
 /** The answer as chosen: the new reading's timing when all of it is taken, else the line's. */
 fun composed(): QuickAsk.Ask? {
  val a = mine?.takeIf { it.after != null && !it.running } ?: return null
  val all = segments.indices.all { segments[it].same || chosen[it] }
  if (all) return a
  val words = Refine.choose(segments, chosen)
  val keptFirst = segments.firstOrNull()?.let { it.same || chosen[0] } ?: true
  val keptLast = segments.lastOrNull()?.let { it.same || chosen[segments.lastIndex] } ?: true
  return a.copy(after = Proofread.layout(a.before, words.joinToString(" "), s.options.lines, s.options.maxChars),
   start = if (keptFirst) a.start else c.startMs, end = if (keptLast) a.end else c.endMs, times = emptyList())
 }
 // Biggest first; the last one picked, else Parakeet Ultra (the best reader of a line measured),
 // else the other Parakeet, else the biggest.
 val models = remember(files) { files.sortedByDescending { java.io.File(Models.directory, it).length() } }
 var model by remember(files) { mutableStateOf(s.options.quickModel.takeIf { it in files }
  ?: listOf("ggml-parakeet-ultra-q8_0.bin", "ggml-parakeet-tdt-0.6b-v3-q8_0.bin").firstOrNull { it in files } ?: models.firstOrNull()) }
 var pick by remember { mutableStateOf(false) }
 var extraBefore by remember(c.id) { mutableLongStateOf(0L) }
 var extraAfter by remember(c.id) { mutableLongStateOf(0L) }
 var more by rememberSaveable { mutableStateOf(false) }
 val pad = PaddingValues(horizontal = 4.dp)
 // At most about two fifths of the screen, scrolling inside, so the player and the list keep room.
 val maxHeight = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * 0.42f).dp
 Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
  Column(Modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
   Row(verticalAlignment = Alignment.CenterVertically) {
    Text("مراجعة سريعة · باقي $left · ${range(c.startMs, c.endMs)}", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
    TextButton(onClick = onClose) { Text("إنهاء") }
   }
   Text(highlightDoubt(c, Color(0xFFFFC069)), style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content), modifier = Modifier.fillMaxWidth())
   Text("السطر يعيد نفسه · المسطّر هو اللي النموذج شاك فيه", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
   Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    OutlinedButton(onClick = onAgain, contentPadding = pad, modifier = Modifier.weight(0.7f)) { Text("↺") }
    Button(onClick = onRight, contentPadding = pad, modifier = Modifier.weight(1f)) { Text("صح") }
    OutlinedButton(onClick = onEdit, contentPadding = pad, modifier = Modifier.weight(1f)) { Text("عدّل") }
    OutlinedButton(onClick = onNext, contentPadding = pad, modifier = Modifier.weight(1f)) { Text("التالي") }
   }
   HorizontalDivider()
   // Read again with another model.
   Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Text("اسأل", style = MaterialTheme.typography.bodyMedium)
    Box(Modifier.weight(1f)) {
     AssistChip(onClick = { pick = true }, label = { Text((model?.let { Models.label(it) } ?: "نزّل نموذجاً") + " ▾", maxLines = 1, overflow = TextOverflow.Ellipsis) })
     DropdownMenu(expanded = pick, onDismissRequest = { pick = false }) {
      models.forEach { f -> DropdownMenuItem(text = { Text(Models.label(f) + if (f == s.selectedModel) " · نموذج التفريغ" else "") }, onClick = { model = f; pick = false }) }
     }
    }
    Button(enabled = model != null && !s.running, onClick = { model?.let { onAsk(it, extraBefore, extraAfter) } }) { Text("اسأل") }
   }
   TextButton(onClick = { more = !more }, contentPadding = pad) {
    Text((if (more) "إخفاء التوسيع والدمج ▴" else "توسيع ودمج ▾") + if (extraBefore + extraAfter > 0) " · قبل ${extraBefore / 1000}ث · بعد ${extraAfter / 1000}ث" else "")
   }
   // Seconds added on each side are read and taken too (for a word cut at the edge).
   if (more) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    OutlinedButton(onClick = { extraBefore = (extraBefore + 1000).coerceAtMost(5000) }, contentPadding = pad, modifier = Modifier.weight(1f)) { Text("+ ثانية قبل") }
    Text(if (extraBefore == 0L && extraAfter == 0L) "السطر فقط" else "قبل ${extraBefore / 1000}ث · بعد ${extraAfter / 1000}ث",
     style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center, modifier = Modifier.weight(1f).clickable { extraBefore = 0L; extraAfter = 0L })
    OutlinedButton(onClick = { extraAfter = (extraAfter + 1000).coerceAtMost(5000) }, contentPadding = pad, modifier = Modifier.weight(1f)) { Text("+ ثانية بعد") }
   }
   if (mine != null) when {
    // (Until the service has started; it may also not start at all, e.g. while the assistant runs.)
    mine.running -> if (s.running) {
     LinearProgressIndicator(progress = { s.progress / 100f }, modifier = Modifier.fillMaxWidth())
     Text("${mine.model} يقرأ السطر…", style = MaterialTheme.typography.bodySmall)
    }
    mine.after != null -> {
     val changes = segments.count { !it.same }
     Text("${mine.model} يقول · اضغط على أي تغيير ترجّعه للأصل", style = MaterialTheme.typography.labelLarge)
     Text(answerText(segments, chosen, MaterialTheme.colorScheme.tertiary, MaterialTheme.colorScheme.onSurfaceVariant) { k -> chosen[k] = !chosen[k] },
      style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Content), modifier = Modifier.fillMaxWidth())
     if (mine.start != c.startMs || mine.end != c.endMs) Text("يوسّع السطر إلى ${range(mine.start, mine.end)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
     val taken = segments.indices.count { !segments[it].same && chosen[it] }
     Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      Button(enabled = taken > 0, onClick = { onTake(0, composed()) }, contentPadding = pad, modifier = Modifier.weight(1f)) {
       Text(if (taken == changes) "خذ كلامه" else "خذ المختار ($taken من $changes)") }
      OutlinedButton(onClick = onKeep, contentPadding = pad, modifier = Modifier.weight(1f)) { Text("خلّ الأصل") }
     }
    }
    else -> Text(mine.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
   }
   // Join the line (with the model's words, when taken from here) to a neighbour.
   val withAnswer = mine != null && mine.after != null && !mine.running
   if (more) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
     OutlinedButton(onClick = { onTake(-1, composed()) }, contentPadding = pad, modifier = Modifier.weight(1f)) { Text("دمج مع السابق") }
     OutlinedButton(onClick = { onTake(1, composed()) }, contentPadding = pad, modifier = Modifier.weight(1f)) { Text("دمج مع التالي") }
    }
    Text((if (withAnswer) "كلام ${mine?.model}" else "كلام السطر") + " يصير آخر السطر السابق، أو أول السطر التالي",
     style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
   }
  }
 }
}

/** The answer word by word: a change taken shows the new words in [color] (dropped words struck
 * through); a change left shows the line's own words underlined. Tapping a change flips it. */
private fun answerText(segments: List<Refine.Segment>, chosen: List<Boolean>, color: Color, muted: Color, onFlip: (Int) -> Unit) = buildAnnotatedString {
 segments.forEachIndexed { k, seg ->
  if (k > 0) append(" ")
  if (seg.same) { append(seg.old.joinToString(" ")); return@forEachIndexed }
  val take = chosen.getOrElse(k) { true }
  val style = when {
   take && seg.new.isNotEmpty() -> SpanStyle(color = color, fontWeight = FontWeight.Bold)
   take -> SpanStyle(color = color, textDecoration = TextDecoration.LineThrough)
   seg.old.isNotEmpty() -> SpanStyle(textDecoration = TextDecoration.Underline)
   else -> SpanStyle(color = muted, textDecoration = TextDecoration.LineThrough)
  }
  val words = if (take && seg.new.isNotEmpty() || !take && seg.old.isEmpty()) seg.new else seg.old
  withLink(androidx.compose.ui.text.LinkAnnotation.Clickable("change$k", androidx.compose.ui.text.TextLinkStyles(style = style)) { onFlip(k) }) {
   append(words.joinToString(" "))
  }
 }
}

/** [after] with the words that differ from [before] in [color]. */
private fun highlightChanges(before: String, after: String, color: Color) = buildAnnotatedString {
 val added = Proofread.changed(Speakers.words(before), Speakers.words(after)).second
 var last = 0
 Regex("\\S+").findAll(after).forEachIndexed { index, m ->
  append(after.substring(last, m.range.first))
  if (index in added) withStyle(SpanStyle(color = color, fontWeight = FontWeight.Bold)) { append(m.value) } else append(m.value)
  last = m.range.last + 1
 }
 append(after.substring(last))
}

/** Burning on its own: any video with a ready subtitle file (e.g. translated elsewhere)
 * or the current transcript. Live preview on top, every burn setting below. */
@Composable private fun BurnScreen(s: StudioState, modifier: Modifier) {
 val context = LocalContext.current
 val scope = rememberCoroutineScope()
 val burn by Burns.state.collectAsStateWithLifecycle()
 val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
  if (uri != null) {
   runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
   scope.launch { selectMedia(context, uri) }
  }
 }
 if (s.uri == null) {
  Column(modifier.padding(24.dp),verticalArrangement=Arrangement.spacedBy(10.dp,Alignment.CenterVertically),horizontalAlignment=Alignment.CenterHorizontally) {
   Text("حرق الترجمة على فيديو",style=MaterialTheme.typography.titleMedium)
   Hint("اختر الفيديو، ثم استورد ملف الترجمة (SRT أو VTT) أو استخدم تفريغ التطبيق. تشوف النتيجة على الفيديو قبل الحرق.")
   Button(onClick={ videoPicker.launch(arrayOf("video/*")) }) { Text("اختيار فيديو") }
  }
  return
 }
 Column(modifier) {
  MediaPlayer(s)
  Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
   Surface(color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.fillMaxWidth()) {
    Row(Modifier.padding(horizontal=12.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically) {
     Column(Modifier.weight(1f)) {
      Text(s.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleSmall)
      Text(if(s.cues.isEmpty()) "لا توجد ترجمة بعد · استوردها بالأسفل" else "${s.cues.size} مقطع"+(if(s.second.isNotEmpty()) " · ومعها ${s.secondName}" else "")+" · اسحب الترجمة على الفيديو لمكانها",
       style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
     }
     TextButton(enabled=!s.running && !burn.running,onClick={ videoPicker.launch(arrayOf("video/*")) }) { Text("فيديو آخر") }
     TextButton(enabled=!s.running && !burn.running,onClick={ Sessions.closeProject() }) { Text("إغلاق") }
    }
   }
   BurnPanel(s, standalone = true)
  }
 }
}

/** Subtitle colours offered in the burn panel. */
private val palette = listOf(0xFFFFFFFF.toInt(),0xFFFFD700.toInt(),0xFF7FDBFF.toInt(),0xFF7CFC9A.toInt(),0xFFFF8A80.toInt(),0xFF000000.toInt())
@Composable private fun ColorDot(color: Int, selected: Boolean, onClick: ()->Unit) {
 Box(Modifier.size(28.dp).border(if(selected) 3.dp else 1.dp, if(selected) MaterialTheme.colorScheme.primary else Color.Gray, RoundedCornerShape(50))
  .padding(4.dp).background(if(android.graphics.Color.alpha(color)==0) Color.Transparent else Color(color), RoundedCornerShape(50)).clickable(onClick=onClick)) {
  if(android.graphics.Color.alpha(color)==0) Text("✕",Modifier.align(Alignment.Center),style=MaterialTheme.typography.labelSmall)
 }
}

/** Slower playback and looping the current cue, for checking hard passages. */
@Composable private fun PlaybackTools(s: StudioState, onBurn: (()->Unit)? = null) {
 val speed by Playback.speed.collectAsStateWithLifecycle()
 val loop by Playback.loop.collectAsStateWithLifecycle()
 CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
  Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal=8.dp),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
   listOf(0.5f,0.75f,1f,1.25f,1.5f).forEach { v -> FilterChip(selected=speed==v,onClick={ Playback.speed.value=v },label={Text("${v}x")}) }
   FilterChip(selected=loop,enabled=s.cues.isNotEmpty(),onClick={ Playback.loop.value=!loop },label={Text("🔁 تكرار المقطع")})
   val wave by Playback.timeline.collectAsStateWithLifecycle()
   FilterChip(selected=wave,onClick={ Playback.timeline.value=!wave },label={Text("〰 الخط الزمني")})
   if (onBurn != null) AssistChip(onClick=onBurn,label={Text("الحرق والدمج ←")})
  }
 }
}

/** Waveform with the cues on it. The playhead stays in the middle: drag to scrub,
 * tap to jump, drag a cue edge to move its start or end. Buttons set the start/end of
 * the cue under the playhead to the playhead, or split it there. All edits can be undone. */
@Composable private fun WaveTimeline(s: StudioState) {
 val context = LocalContext.current
 val wave by Waves.state.collectAsStateWithLifecycle()
 val burn by Burns.state.collectAsStateWithLifecycle()
 LaunchedEffect(s.uri, s.running, burn.running) { s.uri?.let { Waves.load(context, it, s.running || burn.running) } }
 val position by Playback.position.collectAsStateWithLifecycle()
 var span by rememberSaveable { mutableLongStateOf(10_000L) }
 // Edge being dragged: cue id (or REGION), 0 start / 1 end, new time.
 var drag by remember { mutableStateOf<Triple<String, Int, Long>?>(null) }
 val region by Playback.region.collectAsStateWithLifecycle()
 val latestRegion by rememberUpdatedState(region)
 val marking by Playback.marking.collectAsStateWithLifecycle()
 val pick = MaterialTheme.colorScheme.tertiary
 val cues = s.cues
 val latestCues by rememberUpdatedState(cues)
 val latestSpan by rememberUpdatedState(span)
 val latestPosition by rememberUpdatedState(position)
 val editable = !s.running
 val latestEditable by rememberUpdatedState(editable)
 val measurer = androidx.compose.ui.text.rememberTextMeasurer()
 val primary = MaterialTheme.colorScheme.primary
 val ink = MaterialTheme.colorScheme.onSurface
 val waveInk = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)
 val peaks = wave?.takeIf { it.uri == s.uri }?.peaks
 val label = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Content)
 /** Cue under the playhead, or the last one before it. */
 val current = remember(cues, position) { cues.lastOrNull { it.startMs <= position }?.takeIf { position < it.endMs + 1500 } }
 fun bounds(id: String): Pair<Long, Long> {
  val list = latestCues; val i = list.indexOfFirst { it.id == id }
  val before = list.getOrNull(i - 1)?.endMs ?: 0L; val after = list.getOrNull(i + 1)?.startMs ?: Long.MAX_VALUE
  return before to after
 }
 CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
  Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
   Box(Modifier.fillMaxWidth().height(104.dp)
    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
    .pointerInput(Unit) {
     detectTapGestures { o ->
      val t = latestPosition - latestSpan / 2 + (o.x / size.width * latestSpan).toLong()
      Playback.seek?.invoke(t.coerceAtLeast(0))
     }
    }
    .pointerInput(Unit) {
     var scrubFrom = 0L; var moved = 0f
     detectHorizontalDragGestures(
      onDragStart = { o ->
       moved = 0f; scrubFrom = latestPosition
       val msPerPx = latestSpan / size.width.toFloat()
       val start = latestPosition - latestSpan / 2
       val reach = 22.dp.toPx() * msPerPx
       val t = start + (o.x * msPerPx).toLong()
       // An edge of the picked stretch, else the nearest cue edge within reach, starts an
       // edge drag; anything else scrubs.
       val picked = latestRegion?.let { (a, b) -> listOf(Triple(REGION, 0, a), Triple(REGION, 1, b)) }
        ?.minByOrNull { kotlin.math.abs(it.third - t) }?.takeIf { kotlin.math.abs(it.third - t) <= reach }
       drag = picked ?: if (!latestEditable) null else latestCues.asSequence().filter { it.endMs > start && it.startMs < start + latestSpan }
        .flatMap { c -> sequenceOf(Triple(c.id, 0, c.startMs), Triple(c.id, 1, c.endMs)) }
        .minByOrNull { kotlin.math.abs(it.third - t) }?.takeIf { kotlin.math.abs(it.third - t) <= reach }
      },
      onDragEnd = {
       drag?.takeIf { it.first != REGION }?.let { (id, edge, t) ->
        latestCues.firstOrNull { it.id == id }?.let { c -> if (edge == 0) Sessions.retime(id, t, c.endMs) else Sessions.retime(id, c.startMs, t) }
       }
       drag = null
      },
      onDragCancel = { drag = null },
      onHorizontalDrag = { change, dx ->
       change.consume()
       val msPerPx = latestSpan / size.width.toFloat()
       val d = drag
       val r = latestRegion
       if (d != null && d.first == REGION && r != null) {
        val t = d.third + (dx * msPerPx).toLong()
        val moved = if (d.second == 0) t.coerceIn(0L, r.second - 500) else t.coerceAtLeast(r.first + 500)
        drag = d.copy(third = moved)
        Playback.region.value = if (d.second == 0) moved to r.second else r.first to moved
       } else if (d != null) {
        val c = latestCues.firstOrNull { it.id == d.first }
        if (c != null) {
         val (before, after) = bounds(c.id)
         val t = d.third + (dx * msPerPx).toLong()
         drag = d.copy(third = if (d.second == 0) t.coerceIn(before, c.endMs - 200) else t.coerceIn(c.startMs + 200, minOf(after, Long.MAX_VALUE)))
        }
       } else {
        moved += dx
        Playback.seek?.invoke((scrubFrom - moved * msPerPx).toLong().coerceAtLeast(0))
       }
      })
    }) {
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
     val w = size.width; val h = size.height
     val start = position - span / 2
     fun x(t: Long) = (t - start).toFloat() / span * w
     val waveHeight = h * 0.56f
     val mid = waveHeight / 2f + 4f
     if (peaks != null) {
      val msPerPx = span / w
      var px = 0f
      while (px < w) {
       val t0 = start + (px * msPerPx).toLong()
       val i0 = (t0 / Waves.STEP_MS).toInt(); val i1 = ((t0 + 2 * msPerPx) / Waves.STEP_MS).toInt()
       var peak = 0f
       for (i in maxOf(0, i0)..minOf(peaks.size - 1, i1)) if (peaks[i] > peak) peak = peaks[i]
       val a = kotlin.math.sqrt(peak).coerceAtMost(1f) * (waveHeight / 2f - 2f)
       if (a > 0.5f) drawLine(waveInk, androidx.compose.ui.geometry.Offset(px, mid - a), androidx.compose.ui.geometry.Offset(px, mid + a), 1.6f)
       px += 2f
      }
     }
     val top = h * 0.6f; val bottom = h - 4f
     // The picked stretch: shaded, with a handle on each edge (while marking: up to the playhead).
     (region ?: marking?.let { it to maxOf(it, position) })?.let { (a, b) ->
      val l = x(a).coerceIn(0f, w); val r = x(b).coerceIn(0f, w)
      if (r > l) drawRect(pick.copy(alpha = 0.18f), androidx.compose.ui.geometry.Offset(l, 0f), androidx.compose.ui.geometry.Size(r - l, h))
      for (edge in listOf(a, b)) { val ex = x(edge); if (ex in 0f..w) {
       drawLine(pick, androidx.compose.ui.geometry.Offset(ex, 0f), androidx.compose.ui.geometry.Offset(ex, h), 3f)
       drawCircle(pick, 9f, androidx.compose.ui.geometry.Offset(ex, 10f)) } }
     }
     for (c in cues) {
      if (c.endMs <= start || c.startMs >= start + span) continue
      val d = drag?.takeIf { it.first == c.id }
      val cs = if (d?.second == 0) d.third else c.startMs
      val ce = if (d?.second == 1) d.third else c.endMs
      val color = if (c.speaker >= 0) Color(Speakers.color(s.speakers, c.speaker)) else primary
      val left = x(cs); val right = x(ce)
      drawRect(color.copy(alpha = if (c === current) 0.45f else 0.25f), androidx.compose.ui.geometry.Offset(left, top), androidx.compose.ui.geometry.Size(right - left, bottom - top))
      drawRect(color, androidx.compose.ui.geometry.Offset(left, top), androidx.compose.ui.geometry.Size(right - left, bottom - top), style = androidx.compose.ui.graphics.drawscope.Stroke(if (d != null) 3f else 1.2f))
      // Word starts.
      if (c.timed()) for (k in 0 until c.words.size / 2) { val tx = x(c.startMs + c.words[2 * k]); if (tx in left..right) drawLine(ink.copy(alpha = 0.45f), androidx.compose.ui.geometry.Offset(tx, top), androidx.compose.ui.geometry.Offset(tx, top + 7f), 1.5f) }
      val room = right - left - 8f
      // While the tools fold away the timeline shrinks to nothing: no text without room for it.
      if (room > 28f && bottom - top - 8f >= 12f) drawText(measurer, c.text.replace('\n', ' '), androidx.compose.ui.geometry.Offset(left + 4f, top + 8f), label.copy(color = ink),
       overflow = TextOverflow.Ellipsis, maxLines = 1, size = androidx.compose.ui.geometry.Size(room, bottom - top - 8f))
      if (c === current && editable) { drawCircle(color, 7f, androidx.compose.ui.geometry.Offset(left, (top + bottom) / 2)); drawCircle(color, 7f, androidx.compose.ui.geometry.Offset(right, (top + bottom) / 2)) }
     }
     drawLine(primary, androidx.compose.ui.geometry.Offset(w / 2, 0f), androidx.compose.ui.geometry.Offset(w / 2, h), 2.5f)
    }
    if (peaks == null) Text(wave?.takeIf { it.uri == s.uri }?.message ?: "تجهيز موجة الصوت…", Modifier.align(Alignment.TopCenter).padding(6.dp),
     style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
   }
   Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
    TextButton(onClick = { span = (span * 2).coerceAtMost(120_000L) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("−") }
    Text("${span / 1000} ث", style = MaterialTheme.typography.labelSmall)
    TextButton(onClick = { span = (span / 2).coerceAtLeast(2_000L) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("+") }
    val c = current
    val r = region
    if (r != null) {
     OutlinedButton(enabled = position < r.second - 500, onClick = { Playback.region.value = position to r.second }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("⇤ الجزء من هنا") }
     OutlinedButton(enabled = position > r.first + 500, onClick = { Playback.region.value = r.first to position }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("الجزء إلى هنا ⇥") }
    } else if (c != null && editable) {
     val (before, after) = remember(cues, c.id) { bounds(c.id) }
     OutlinedButton(enabled = position < c.endMs - 200 && position >= before, onClick = { Sessions.retime(c.id, position, c.endMs) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("⇤ البداية هنا") }
     OutlinedButton(enabled = position > c.startMs + 200 && position <= after, onClick = { Sessions.retime(c.id, c.startMs, position) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("النهاية هنا ⇥") }
     OutlinedButton(enabled = position > c.startMs + 100 && position < c.endMs - 100 && c.wordList().size > 1, onClick = {
      if (Sessions.splitAt(c.id, position)) Toast.makeText(context, "قُسّم المقطع · ↶ للتراجع", Toast.LENGTH_SHORT).show() }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("✂ تقسيم هنا") }
    }
   }
   if (region != null) Hint("اسحب طرفي الجزء الملوّن على الموجة لتعديله.")
  }
 }
}

/** Marking, while watching, a stretch whose speech was not written: a tap at its start, a tap at
 * its end, then it is transcribed on its own. Sits under the player, outside the folding tools. */
@Composable private fun RegionBar(s: StudioState) {
 val context = LocalContext.current
 val position by Playback.position.collectAsStateWithLifecycle()
 val marking by Playback.marking.collectAsStateWithLifecycle()
 val region by Playback.region.collectAsStateWithLifecycle()
 var dialog by remember { mutableStateOf(false) }
 Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 2.dp),
  horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
  val from = marking
  val picked = region
  when {
   from != null -> {
    // The tap comes a little after the voice ends: nothing is cut.
    Button(enabled = position > from + 500, onClick = { Playback.region.value = from to position + 500; Playback.marking.value = null },
     contentPadding = PaddingValues(horizontal = 12.dp)) { Text("🏁 نهاية الجزء · ${Models.duration(((position - from) / 1000).coerceAtLeast(0))}") }
    TextButton(onClick = { Playback.marking.value = null }) { Text("إلغاء") }
    Text("خلّه يشتغل، ولما يخلص الكلام اضغط «نهاية»", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
   }
   picked != null -> {
    Text(range(picked.first, picked.second), style = MaterialTheme.typography.labelMedium)
    Button(enabled = !s.running, onClick = { dialog = true }, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("فرّغ الجزء · ${Models.duration((picked.second - picked.first) / 1000)}") }
    TextButton(onClick = { Playback.region.value = null }) { Text("✕") }
   }
   else -> {
    // A tap comes a moment after the voice starts: the start is set a second earlier.
    OutlinedButton(onClick = { Playback.region.value = null; Playback.marking.value = (position - 1000).coerceAtLeast(0L) },
     contentPadding = PaddingValues(horizontal = 12.dp)) { Text("📍 بداية جزء") }
    Text("سمعت كلام ما انكتب؟ اضغط عند بدايته ثم عند نهايته", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
   }
  }
 }
 if (dialog) region?.let { (a, b) -> RegionDialog(s, a, b, onDismiss = { dialog = false }, onDiagnose = {
  dialog = false
  start(context, null, ranges = longArrayOf(minOf(a, b), maxOf(a, b)), model = s.selectedModel, diagnose = true)
 }) { range, model, boost, noise ->
  dialog = false
  start(context, null, ranges = range, model = model, region = true, boost = boost, noise = noise)
 } }
}

/** Transcribe one picked stretch, where speech was missed: model and audio preparation for this
 * stretch only; the result comes back as a suggestion to accept or reject. */
@Composable private fun RegionDialog(s: StudioState, a: Long, b: Long, onDismiss: ()->Unit, onDiagnose: ()->Unit, onStart: (LongArray, String, Boolean, Int)->Unit) {
 val files by Models.files.collectAsStateWithLifecycle()
 val sized = remember(files) { files.map { it to java.io.File(Models.directory, it).length() }.sortedByDescending { it.second } }
 var choice by remember { mutableStateOf(Models.turbo.firstOrNull { it in files } ?: sized.firstOrNull()?.first) }
 var boost by remember { mutableStateOf(true) }
 var noise by remember { mutableIntStateOf(s.options.noise) }
 // Widened so no cue is cut in half: those cues are re-transcribed whole.
 val (from, to) = remember(s.cues, a, b) { Refine.cover(s.cues, a, b) }
 val existing = remember(s.cues, from, to) { Refine.inside(s.cues, from, to) }
 AlertDialog(onDismissRequest=onDismiss,title={Text("تفريغ الجزء المحدد")},text={
  Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(6.dp)) {
   Text("${range(from, to)} · ${Models.duration((to - from) / 1000)}",style=MaterialTheme.typography.bodyMedium)
   Hint(when {
    existing.isEmpty() -> "ما فيه ترجمة هنا حالياً."
    from < minOf(a, b) || to > maxOf(a, b) -> "يُعاد تفريغ ${existing.size} مقطع هنا، وامتد التحديد ليشمل المقاطع اللي كان يقطعها."
    else -> "يُعاد تفريغ ${existing.size} مقطع هنا."
   })
   Text("النموذج",style=MaterialTheme.typography.bodyMedium,modifier=Modifier.padding(top=4.dp))
   sized.forEach { (f, bytes) ->
    Row(Modifier.fillMaxWidth().clickable { choice=f }.padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
     RadioButton(selected=choice==f,onClick=null)
     Column(Modifier.padding(start=8.dp)) {
      Text(Models.label(f),style=MaterialTheme.typography.bodyMedium)
      Text("${bytes/1048576} MB"+(if(f==s.selectedModel) " · المستخدم في التفريغ" else ""),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
     }
    }
   }
   Text("الصوت لهذا الجزء",style=MaterialTheme.typography.bodyMedium,modifier=Modifier.padding(top=4.dp))
   Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
    FilterChip(selected=boost,onClick={ boost=!boost },label={Text("تقوية الهمس")})
    Text("· الضوضاء:",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    noiseChoices.forEachIndexed { i, label -> FilterChip(selected=noise==i,onClick={ noise=i },label={Text(label)}) }
   }
   Hint(audioHint(s.options.copy(boost = boost, noise = noise)))
   Hint("يفرّغ بأدق طريقة (بحث شعاعي) ولا يتجاهل الكلام الخافت. النتيجة تطلع اقتراحاً تسمعه وتقبله أو ترفضه.")
   Hint("«تشخيص»: ما يغيّر شي، يقيس ليش الكلام هنا ضاع: هل Silero سمعه، وكم مستوى الصوت، وكم كلمة يسمع كل نموذج لما يقرأ الجزء لحاله. أرقام بس، بدون كلام، تقدر تنسخها وترسلها.")
  }
 },confirmButton={TextButton(enabled=choice!=null && !s.running,onClick={ choice?.let { onStart(longArrayOf(from, to), it, boost, noise) } }){Text("ابدأ")}},dismissButton={Row {
  TextButton(enabled=!s.running && s.selectedModel.isNotBlank(),onClick=onDiagnose){Text("تشخيص")}
  TextButton(onClick=onDismiss){Text("إلغاء")}
 }})
}

/** Import a (translated) subtitle file and burn subtitles into the video. */
@Composable private fun BurnPanel(s: StudioState, standalone: Boolean = false) {
 val context = LocalContext.current
 val scope = rememberCoroutineScope()
 val burn by Burns.state.collectAsStateWithLifecycle()
 var opened by rememberSaveable { mutableStateOf(false) }
 val open = opened || standalone
 DisposableEffect(open) { BurnUi.editing.value = open; onDispose { BurnUi.editing.value = false } }
 var pending by remember { mutableStateOf<Pair<String,List<Cue>>?>(null) }
 val o = s.options
 fun set(f: (Options)->Options) = Sessions.update { it.copy(options=f(it.options)) }
 val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
  if (uri == null) return@rememberLauncherForActivityResult
  scope.launch {
   val parsed = withContext(Dispatchers.IO) { runCatching {
    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "subtitles"
    name to Srt.parseFile(Srt.decode(context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }))
   } }
   parsed.onSuccess { (name, cues) ->
    if (cues.isEmpty()) Toast.makeText(context, "لم يُعثر على مقاطع صالحة في الملف", Toast.LENGTH_LONG).show()
    else if (s.cues.isEmpty()) { Sessions.replaceCues(cues, "استُوردت ${cues.size} مقطع من $name") } else pending = name to cues
   }.onFailure { Toast.makeText(context, "تعذّر قراءة الملف: ${it.message}", Toast.LENGTH_LONG).show() }
  }
 }
 val secondImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
  if (uri == null) return@rememberLauncherForActivityResult
  scope.launch {
   val parsed = withContext(Dispatchers.IO) { runCatching {
    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "subtitles"
    name to Srt.parseFile(Srt.decode(context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }))
   } }
   parsed.onSuccess { (name, cues) ->
    if (cues.isEmpty()) Toast.makeText(context, "لم يُعثر على مقاطع صالحة في الملف", Toast.LENGTH_LONG).show()
    else Sessions.update { it.copy(second = cues, secondName = name) }
   }.onFailure { Toast.makeText(context, "تعذّر قراءة الملف: ${it.message}", Toast.LENGTH_LONG).show() }
  }
 }
 var fonts by remember { mutableStateOf(Fonts.all(context)) }
 val fontImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
  if (uri == null) return@rememberLauncherForActivityResult
  scope.launch {
   val id = withContext(Dispatchers.IO) { runCatching {
    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "font.ttf"
    Fonts.import(context, uri, name)
   } }
   id.onSuccess { f -> fonts = Fonts.all(context); set { it.copy(burnFont = f) } }.onFailure { Toast.makeText(context, "الملف ليس خطاً صالحاً (TTF / OTF)", Toast.LENGTH_LONG).show() }
  }
 }
 val logoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
  if (uri != null) { runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }; set { it.copy(logo = uri.toString()) } }
 }
 var clipStart by remember { mutableLongStateOf(-1L) }
 var clipEnd by remember { mutableLongStateOf(-1L) }
 var vertical by rememberSaveable { mutableStateOf(false) }
 val position by Playback.position.collectAsStateWithLifecycle()
 Surface(color=MaterialTheme.colorScheme.surface,modifier=Modifier.fillMaxWidth()) {
  Column(Modifier.padding(horizontal=12.dp,vertical=4.dp)) {
   if(!standalone) Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth().clickable { opened=!opened }.padding(vertical=6.dp)) {
    Text("حرق الترجمة واستيرادها",style=MaterialTheme.typography.titleSmall,modifier=Modifier.weight(1f))
    if(burn.running) Text("${burn.progress}%",color=MaterialTheme.colorScheme.primary,modifier=Modifier.padding(end=8.dp))
    Text(if(open) "▴" else "▾")
   }
   if(open) Column(verticalArrangement=Arrangement.spacedBy(6.dp),modifier=if(standalone) Modifier.padding(bottom=16.dp) else Modifier.heightIn(max=380.dp).verticalScroll(rememberScrollState()).padding(bottom=8.dp)) {
    Text("الترجمة",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
    OutlinedButton(enabled=!s.running && !burn.running,onClick={ importer.launch(arrayOf("application/x-subrip","text/vtt","text/plain","application/octet-stream","*/*")) },modifier=Modifier.fillMaxWidth()) { Text("استيراد ترجمة (SRT / VTT)") }
    Hint("ترجم ملف SRT ببرنامجك ثم استورده هنا؛ يظهر على الفيديو مباشرة قبل الحرق.")
    Row(verticalAlignment=Alignment.CenterVertically) {
     OutlinedButton(enabled=!burn.running,onClick={ secondImporter.launch(arrayOf("application/x-subrip","text/vtt","text/plain","application/octet-stream","*/*")) },modifier=Modifier.weight(1f)) {
      Text(if(s.second.isEmpty()) "إضافة ترجمة ثانية (لغتين)" else "الثانية: ${s.secondName}",maxLines=1,overflow=TextOverflow.Ellipsis)
     }
     if(s.second.isNotEmpty()) TextButton(enabled=!burn.running,onClick={ Sessions.update { it.copy(second=emptyList(), secondName="") } }) { Text("إزالة") }
    }
    if(s.second.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
     Text("لون الثانية",style=MaterialTheme.typography.bodySmall)
     palette.forEach { c -> ColorDot(c, o.secondColor==c) { set { it.copy(secondColor=c) } } }
     FilterChip(selected=o.secondScale<0.9f,onClick={ set { it.copy(secondScale=if(it.secondScale<0.9f) 1f else 0.85f) } },label={Text("أصغر")})
    }
    Text("الشكل",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
    // Saved looks: one tap applies a whole style (font, colours, size, box, place).
    val styles by BurnStyles.list.collectAsStateWithLifecycle()
    var savingStyle by remember { mutableStateOf(false) }
    var managingStyles by remember { mutableStateOf(false) }
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
     if(styles.isNotEmpty()) Text("ستايلاتي",style=MaterialTheme.typography.bodySmall)
     styles.forEach { st -> FilterChip(selected=BurnStyles.isOn(st,o),enabled=!burn.running,onClick={ set { BurnStyles.applyTo(st,it) } },label={Text(st.name)}) }
     AssistChip(enabled=!burn.running,onClick={savingStyle=true},label={Text(if(styles.isEmpty()) "+ احفظ هذا الشكل كستايل" else "+ حفظ")})
     if(styles.isNotEmpty()) AssistChip(onClick={managingStyles=true},label={Text("حذف…")})
    }
    if(savingStyle) {
     var name by remember { mutableStateOf("ستايل ${styles.size+1}") }
     val exists = styles.any { it.name==name.trim() }
     AlertDialog(onDismissRequest={savingStyle=false},title={Text("حفظ الشكل الحالي")},
      text={ OutlinedTextField(value=name,onValueChange={name=it.take(40)},singleLine=true,label={Text("الاسم")},
       supportingText={ Text(if(exists) "يستبدل الستايل اللي بنفس الاسم" else "الخط والألوان والحجم والصندوق والمكان") }) },
      confirmButton={ TextButton(enabled=name.isNotBlank(),onClick={ BurnStyles.save(name,o); savingStyle=false; Toast.makeText(context,"حُفظ «${name.trim()}»",Toast.LENGTH_SHORT).show() }) { Text("حفظ") } },
      dismissButton={ TextButton(onClick={savingStyle=false}) { Text("إلغاء") } })
    }
    if(managingStyles) AlertDialog(onDismissRequest={managingStyles=false},title={Text("الستايلات المحفوظة")},
     text={ Column { if(styles.isEmpty()) Text("ما فيه ستايلات.")
      styles.forEach { st -> Row(verticalAlignment=Alignment.CenterVertically) { Text(st.name,modifier=Modifier.weight(1f)); TextButton(onClick={ BurnStyles.delete(st.name) }) { Text("حذف") } } } } },
     confirmButton={ TextButton(onClick={managingStyles=false}) { Text("تم") } })
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
     fonts.forEach { f -> FilterChip(selected=o.burnFont==f.id,enabled=!burn.running,onClick={ set { it.copy(burnFont=f.id) } },label={Text(f.label,fontFamily=androidx.compose.ui.text.font.FontFamily(Fonts.typeface(context,f.id)))}) }
     AssistChip(enabled=!burn.running,onClick={ fontImporter.launch(arrayOf("font/ttf","font/otf","application/x-font-ttf","application/octet-stream","*/*")) },label={Text("+ خط من الجهاز")})
    }
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
     Text("لون النص",style=MaterialTheme.typography.bodySmall)
     palette.forEach { c -> ColorDot(c, o.burnColor==c) { set { it.copy(burnColor=c) } } }
    }
    val timedShare = remember(s.cues) { if(s.cues.isEmpty()) 0 else s.cues.count { it.timed() } * 100 / s.cues.size }
    Toggle("إبراز الكلمة المنطوقة · كاريوكي","تتلوّن كل كلمة لحظة نطقها، بأسلوب الشورتس."+(if(s.cues.isNotEmpty() && timedShare<50) " يحتاج توقيت الكلمات: أعد التفريغ بهذا الإصدار." else ""),o.karaoke,!burn.running) { v -> set { it.copy(karaoke=v) } }
    if(o.karaoke) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
     Text("لون الكلمة",style=MaterialTheme.typography.bodySmall)
     (listOf(0xFFFFD54F.toInt(),0xFF4DD0E1.toInt(),0xFF7CFC9A.toInt(),0xFFFF8A80.toInt()) + palette.take(1)).forEach { c -> ColorDot(c, o.karaokeColor==c) { set { it.copy(karaokeColor=c) } } }
    }
    if(s.speakers.isNotEmpty()) Toggle("لون لكل متحدث","يُلوَّن كلام كل متحدث بلونه (من «المتحدثون» في تبويب التفريغ).",o.speakerColors,!burn.running) { v -> set { it.copy(speakerColors=v) } }
    // Any text size, as a share of the middle one.
    Row(verticalAlignment=Alignment.CenterVertically) {
     Text("حجم الخط ${(o.burnTextScale*100+0.5f).toInt()}%",style=MaterialTheme.typography.bodySmall,modifier=Modifier.width(112.dp))
     Slider(value=o.burnTextScale,onValueChange={ v -> set { it.copy(burnTextScale=v) } },valueRange=0.5f..1.8f,enabled=!burn.running,modifier=Modifier.weight(1f))
    }
    // Behind the text: nothing, an outline, or a box (its transparency, colour and width).
    Text("خلف النص",style=MaterialTheme.typography.bodyMedium)
    val back = when { o.burnBox -> 2; android.graphics.Color.alpha(o.burnOutline) > 0 -> 1; else -> 0 }
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
     FilterChip(selected=back==0,enabled=!burn.running,onClick={ set { it.copy(burnBox=false,burnOutline=0) } },label={Text("بدون")})
     FilterChip(selected=back==1,enabled=!burn.running,onClick={ set { it.copy(burnBox=false,burnOutline=if(android.graphics.Color.alpha(it.burnOutline)>0) it.burnOutline else 0xFF000000.toInt()) } },label={Text("حدود")})
     FilterChip(selected=back==2,enabled=!burn.running,onClick={ set { it.copy(burnBox=true) } },label={Text("صندوق")})
    }
    if(back!=2) Toggle("ظل خفيف","ظل ناعم تحت الكلام يوضّحه فوق المشاهد الفاتحة.",o.burnShadow,!burn.running) { v -> set { it.copy(burnShadow=v) } }
    if(back==1) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
     Text("لون الحدود",style=MaterialTheme.typography.bodySmall)
     listOf(0xFF000000.toInt(),0xFF0D1B3D.toInt(),0xFF3D0D0D.toInt()).forEach { c -> ColorDot(c, o.burnOutline==c) { set { it.copy(burnOutline=c) } } }
    }
    if(back==2) {
     Row(verticalAlignment=Alignment.CenterVertically) {
      Text("الشفافية ${((1f-o.burnBoxAlpha)*100+0.5f).toInt()}%",style=MaterialTheme.typography.bodySmall,modifier=Modifier.width(112.dp))
      Slider(value=1f-o.burnBoxAlpha,onValueChange={ v -> set { it.copy(burnBoxAlpha=1f-v) } },valueRange=0f..1f,enabled=!burn.running,modifier=Modifier.weight(1f))
     }
     Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
      Text("لون الصندوق",style=MaterialTheme.typography.bodySmall)
      listOf(0xFF000000.toInt(),0xFFFFFFFF.toInt(),0xFF0D1B3D.toInt(),0xFF3A3A3A.toInt()).forEach { c -> ColorDot(c, o.burnBoxColor==c) { set { it.copy(burnBoxColor=c) } } }
     }
     Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
      FilterChip(selected=!o.burnBoxWide&&!o.burnBoxOne,enabled=!burn.running,onClick={ set { it.copy(burnBoxWide=false,burnBoxOne=false) } },label={Text("لكل سطر")})
      FilterChip(selected=!o.burnBoxWide&&o.burnBoxOne,enabled=!burn.running,onClick={ set { it.copy(burnBoxWide=false,burnBoxOne=true) } },label={Text("صندوق واحد")})
      FilterChip(selected=o.burnBoxWide,enabled=!burn.running,onClick={ set { it.copy(burnBoxWide=true) } },label={Text("بعرض الشاشة")})
     }
    }
    Text("المكان: اسحب الترجمة على الفيديو، أو اختر:",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
     listOf("أسفل" to 0.88f,"فوق الأسفل" to 0.72f,"الوسط" to 0.5f,"أعلى" to 0.12f).forEach { (label,y) ->
      FilterChip(selected=kotlin.math.abs(o.burnY-y)<0.01f && o.burnX==0f,enabled=!burn.running,onClick={ set { it.copy(burnX=0f,burnY=y) } },label={Text(label)})
     }
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
     Text("↕",modifier=Modifier.width(24.dp))
     Slider(value=o.burnY,onValueChange={ v -> set { it.copy(burnY=v) } },valueRange=0f..1f,enabled=!burn.running,modifier=Modifier.weight(1f))
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
     Text("↔",modifier=Modifier.width(24.dp))
     // Sliders run left-to-right like the picture.
     CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
      Slider(value=o.burnX,onValueChange={ v -> set { it.copy(burnX=v) } },valueRange=-1f..1f,enabled=!burn.running,modifier=Modifier.weight(1f))
     }
    }
    Toggle("المنطقة الآمنة","يظلّل أماكن أزرار الشورتس وتيك توك في الفيديو العمودي حتى لا تغطي الترجمة.",o.safeArea,true) { v -> set { it.copy(safeArea=v) } }
    Text("الإخراج",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
     listOf(0 to "الدقة الأصلية",1 to "1080p",2 to "720p").forEach { (r,label) -> FilterChip(selected=o.burnRes==r,enabled=!burn.running,onClick={ set { it.copy(burnRes=r) } },label={Text(label)}) }
     FilterChip(selected=o.burnHevc,enabled=!burn.running,onClick={ set { it.copy(burnHevc=!it.burnHevc) } },label={Text("HEVC · حجم أصغر")})
     FilterChip(selected=o.burnFps30,enabled=!burn.running,onClick={ set { it.copy(burnFps30=!it.burnFps30) } },label={Text("30 إطار · أسرع")})
    }
    Toggle("انقل الفيديو الأصلي لسلة المحذوفات بعد الحرق","بعد حرق الفيديو كامل بنجاح فقط، ومدة الناتج نفس الأصل. ترجعه من سلة المحذوفات خلال 30 يوم. ما يلمس الأصل إذا حرقت مقطع منه.",o.burnTrashSource,!burn.running) { v -> set { it.copy(burnTrashSource=v) } }
    if(o.burnTrashSource && !MediaStore.canManageMedia(context)) TextButton(onClick={ runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_MANAGE_MEDIA,Uri.parse("package:${context.packageName}"))) } }) {
     Text("بدون سؤال كل مرة: اسمح بـ«إدارة الوسائط»")
    }
    Hint("السرعة: «30 إطار» يخلّي فيديو الـ60 إطار ينحرق أسرع تقريباً الضعف (فيديو 30 أو 24 إطار ما يتغير). والدقة الأقل أسرع بعد: 4K ياخذ تقريباً 4 أضعاف وقت 1080p.")
    Text("الجودة",style=MaterialTheme.typography.bodyMedium)
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
     listOf(2 to "أعلى جودة",1 to "مثل الأصل",0 to "حجم أصغر").forEach { (q,label) -> FilterChip(selected=o.burnQuality==q,enabled=!burn.running,onClick={ set { it.copy(burnQuality=q) } },label={Text(label)}) }
    }
    Hint(when(o.burnQuality) {
     2 -> "معدل بيانات أعلى من الأصل بمرة ونص، فلا تفقد الصورة شيئاً من إعادة الترميز. الملف أكبر."
     1 -> "بنفس معدل بيانات الفيديو الأصلي تقريباً."
     else -> "أصغر حجماً للمشاركة السريعة، مع فقد بسيط في التفاصيل."
    })
    Toggle("تحويل إلى عمودي 9:16","للفيديو الأفقي: الصورة في المنتصف وخلفها نسخة مموهة منها.",vertical,!burn.running) { vertical=it }
    Text("قص مقطع (اختياري)",style=MaterialTheme.typography.bodyMedium)
    Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
     OutlinedButton(enabled=!burn.running,onClick={ clipStart=position; if(clipEnd in 0..position) clipEnd=-1 },contentPadding=PaddingValues(horizontal=8.dp)) { Text(if(clipStart>=0) "من ${range(clipStart,clipStart).substringBefore(" →")}" else "البداية من هنا") }
     OutlinedButton(enabled=!burn.running,onClick={ clipEnd=position },contentPadding=PaddingValues(horizontal=8.dp)) { Text(if(clipEnd>=0) "إلى ${range(clipEnd,clipEnd).substringBefore(" →")}" else "النهاية هنا") }
     if(clipStart>=0 || clipEnd>=0) TextButton(onClick={ clipStart=-1; clipEnd=-1 }) { Text("كامل") }
    }
    if(clipEnd>=0 && clipStart>=0 && clipEnd<=clipStart) Text("النهاية يجب أن تكون بعد البداية.",color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
    Hint("شغّل الفيديو إلى البداية واضغط «البداية من هنا»، ثم إلى النهاية واضغط «النهاية هنا».")
    Text("الشعار (اختياري)",style=MaterialTheme.typography.bodyMedium)
    Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
     OutlinedButton(enabled=!burn.running,onClick={ logoPicker.launch(arrayOf("image/png","image/*")) }) { Text(if(o.logo.isBlank()) "اختيار صورة" else "تغيير الشعار") }
     if(o.logo.isNotBlank()) TextButton(onClick={ set { it.copy(logo="") } }) { Text("إزالة") }
    }
    if(o.logo.isNotBlank()) {
     Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
      listOf(0 to "أعلى يمين",1 to "أعلى يسار",2 to "أسفل يمين",3 to "أسفل يسار").forEach { (c,label) -> FilterChip(selected=o.logoCorner==c,onClick={ set { it.copy(logoCorner=c) } },label={Text(label)}) }
     }
     Row(verticalAlignment=Alignment.CenterVertically) { Text("الحجم",style=MaterialTheme.typography.bodySmall,modifier=Modifier.width(56.dp)); Slider(value=o.logoSize,onValueChange={ v -> set { it.copy(logoSize=v) } },valueRange=0.06f..0.4f,modifier=Modifier.weight(1f)) }
     Row(verticalAlignment=Alignment.CenterVertically) { Text("الوضوح",style=MaterialTheme.typography.bodySmall,modifier=Modifier.width(56.dp)); Slider(value=o.logoAlpha,onValueChange={ v -> set { it.copy(logoAlpha=v) } },valueRange=0.2f..1f,modifier=Modifier.weight(1f)) }
    }
    if(burn.running) {
     LinearProgressIndicator(progress={burn.progress/100f},modifier=Modifier.fillMaxWidth())
     Text(burn.message,style=MaterialTheme.typography.bodySmall)
     Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
      OutlinedButton(onClick={ BurnService.cancel(context) },modifier=Modifier.weight(1f)) { Text("إيقاف الحرق") }
      Button(onClick={ Performance.on.value = true },modifier=Modifier.weight(1.4f)) { Text("وضع الأداء") }
     }
    } else {
     Text("دمج فوري بدون حرق",style=MaterialTheme.typography.bodyMedium)
     Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
      OutlinedButton(enabled=s.cues.isNotEmpty(),onClick={ BurnService.mux(context,"mp4") },modifier=Modifier.weight(1f)) { Text("MP4") }
      OutlinedButton(enabled=s.cues.isNotEmpty(),onClick={ BurnService.mux(context,"mkv") },modifier=Modifier.weight(1f)) { Text("MKV") }
     }
     Hint("ثوانٍ فقط: الترجمة (واللغة الثانية إن وُجدت) تُضاف كمسار يُشغَّل ويُطفأ من المشغّل، والفيديو يُنسخ كما هو بلا إعادة ترميز. MKV أوسع دعماً للخطوط العربية في المشغلات.")
     Button(enabled=s.cues.isNotEmpty() && !s.running,onClick={
      BurnRequest.clipStart = clipStart.coerceAtLeast(0); BurnRequest.clipEnd = if (clipEnd > clipStart.coerceAtLeast(0)) clipEnd else -1
      BurnRequest.vertical = vertical
      BurnService.start(context)
     },modifier=Modifier.fillMaxWidth()) { Text("حرق الترجمة في الفيديو") }
     if(burn.message.isNotBlank()) Text(burn.message,style=MaterialTheme.typography.bodySmall)
     burn.output?.let { uri -> Row {
      TextButton(onClick={ runCatching { context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,"video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) } }) { Text("فتح الفيديو") }
      TextButton(onClick={ context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"مشاركة الفيديو")) }) { Text("مشاركة") }
     } }
     Hint("يستخدم معالج الفيديو في الجوال، والصوت يُنسخ كما هو. يكمل والشاشة مطفأة.")
    }
   }
  }
 }
 pending?.let { (name, cues) -> AlertDialog(onDismissRequest={pending=null},title={Text("استبدال الترجمة الحالية؟")},
  text={Text("سيُستبدل ${s.cues.size} مقطع بـ ${cues.size} مقطع من $name. احفظ الحالية أولاً إن أردت الاحتفاظ بها.")},
  confirmButton={TextButton(onClick={ Sessions.replaceCues(cues,"استُوردت ${cues.size} مقطع من $name"); pending=null }){Text("استيراد")}},
  dismissButton={TextButton(onClick={pending=null}){Text("إلغاء")}}) }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable private fun MediaPlayer(s: StudioState) {
 val context=LocalContext.current
 val owner=LocalLifecycleOwner.current
 val player=remember(s.uri) { ExoPlayer.Builder(context).build().apply { setMediaItem(MediaItem.fromUri(s.uri!!));prepare() } }
 var error by remember(s.uri) { mutableStateOf<String?>(null) }
 var videoSize by remember(s.uri) { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
 DisposableEffect(player, owner) {
  Playback.pendingSeek?.let { player.seekTo(it); player.play(); Playback.pendingSeek = null }
  Playback.position.value = player.currentPosition
  Playback.seek = { player.seekTo(it); Playback.position.value = it }
  Playback.playAt = { player.seekTo(it); player.play(); Playback.position.value = it }
  Playback.pause = { player.pause() }
  val observer = LifecycleEventObserver { _, event ->
   if (event == Lifecycle.Event.ON_STOP) player.pause()
  }
  val listener = object : Player.Listener {
   override fun onPlayerError(e: androidx.media3.common.PlaybackException) {
    error = e.localizedMessage
   }
   // Display size (rotation already applied), to place the preview exactly on the picture.
   override fun onVideoSizeChanged(size: androidx.media3.common.VideoSize) {
    if (size.width > 0 && size.height > 0) videoSize = androidx.compose.ui.unit.IntSize((size.width * size.pixelWidthHeightRatio).toInt(), size.height)
   }
   override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
    Playback.position.value = newPosition.positionMs
   }
  }
  player.addListener(listener)
  owner.lifecycle.addObserver(observer)
  onDispose {
   Playback.seek = null; Playback.playAt = null; Playback.pause = null
   owner.lifecycle.removeObserver(observer)
   player.removeListener(listener)
   player.release()
  }
 }
 val speed by Playback.speed.collectAsStateWithLifecycle()
 LaunchedEffect(player, speed) { player.setPlaybackSpeed(speed) }
 var loopCue by remember { mutableStateOf<Cue?>(null) }
 val cuesNow by rememberUpdatedState(s.cues)
 LaunchedEffect(player, owner) {
  owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
   while (isActive) {
    if (player.isPlaying) Playback.position.value = player.currentPosition
    // Quick review: back to the start of the line under review when it ends (unless the
    // user moved elsewhere).
    val hold = Playback.hold.value
    if (hold != null && player.isPlaying) {
     val now = player.currentPosition
     if (now >= hold.second && now < hold.second + 1500) { player.seekTo(hold.first); Playback.position.value = hold.first }
    }
    // Loop: jump back to the start of the cue that was playing when it ends.
    if (hold == null && Playback.loop.value && player.isPlaying) {
     val now = player.currentPosition
     val cue = loopCue?.takeIf { now in it.startMs - 200..it.endMs + 150 } ?: cuesNow.lastOrNull { it.startMs <= now && now < it.endMs }
     loopCue = cue
     if (cue != null && now >= cue.endMs) { player.seekTo(cue.startMs); Playback.position.value = cue.startMs }
    } else loopCue = null
    delay(if (player.isPlaying) 50 else 250)
   }
  }
 }
 val position = Playback.position.collectAsStateWithLifecycle()
 // As burned: voices shown with dashes or names, optionally in their own colours.
 val presented = remember(s.cues, s.options.speakerStyle, s.speakers) { Speakers.present(s.cues, s.options.speakerStyle, s.speakers) }
 val timeline = remember(presented) { CueTimeline(presented) }
 val active by remember(timeline) { derivedStateOf { timeline.activeAt(position.value) } }
 val text = active.joinToString("\n") { it.text.trim() }
 val originals = remember(s.cues) { s.cues.associate { it.id to it.text } }
 val spoken = if (s.options.karaoke) karaokeRanges(active, originals, position.value) else emptyList()
 val lineColors = if (s.options.speakerColors) active.flatMap { c -> val n = c.text.trim().split('\n').size; val v = Speakers.lineSpeakers(c.copy(text = c.text.trim()))
  List(n) { k -> v.getOrNull(k)?.takeIf { it >= 0 }?.let { id -> Speakers.color(s.speakers, id) } } } else emptyList()
 val secondTimeline = remember(s.second) { CueTimeline(s.second) }
 val secondText by remember(secondTimeline) { derivedStateOf { secondTimeline.textAt(position.value) } }
 // Video surfaces and transport controls stay left-to-right.
 val positioning by BurnUi.editing.collectAsStateWithLifecycle()
 CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
  BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(16f/9f).background(Color.Black)) {
   AndroidView(factory={PlayerView(it).apply { this.player=player; useController=true }},update={it.player=player},modifier=Modifier.fillMaxSize())
   if (s.options.safeArea && videoSize.height > videoSize.width) SafeAreaGuide(videoSize, constraints.maxWidth, constraints.maxHeight)
   SubtitlePreview(if(text.isBlank() && secondText.isBlank() && positioning) "اسحب الترجمة إلى المكان المناسب" else text, secondText, s.options, videoSize, constraints.maxWidth, constraints.maxHeight, positioning, lineColors, spoken)
   error?.let {Text(it,Modifier.align(Alignment.Center).background(Color.Black).padding(8.dp),color=MaterialTheme.colorScheme.error)}
  }
 }
}

/** Where Shorts/Reels/TikTok buttons and captions usually cover a 9:16 video. */
@Composable private fun SafeAreaGuide(video: androidx.compose.ui.unit.IntSize, boxWidth: Int, boxHeight: Int) {
 val scale = minOf(boxWidth / video.width.toFloat(), boxHeight / video.height.toFloat())
 val w = video.width * scale; val h = video.height * scale
 val left = (boxWidth - w) / 2f; val top = (boxHeight - h) / 2f
 androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
  val zone = Color(0x55FF4D4D)
  drawRect(zone, androidx.compose.ui.geometry.Offset(left, top), androidx.compose.ui.geometry.Size(w, h * 0.10f))                  // top bar
  drawRect(zone, androidx.compose.ui.geometry.Offset(left, top + h * 0.80f), androidx.compose.ui.geometry.Size(w, h * 0.20f))     // caption, channel name
  drawRect(zone, androidx.compose.ui.geometry.Offset(left + w * 0.84f, top + h * 0.38f), androidx.compose.ui.geometry.Size(w * 0.16f, h * 0.42f)) // buttons
 }
}

/** True while the burn panel is open: the preview text can then be dragged. */
private object BurnUi { val editing = kotlinx.coroutines.flow.MutableStateFlow(false) }

/** The subtitle exactly as it will be burned: same size relative to the video,
 * same outline or box, same place. Drag it to move it. */
@Composable private fun SubtitlePreview(text: String, second: String, o: Options, video: androidx.compose.ui.unit.IntSize, boxWidth: Int, boxHeight: Int, draggable: Boolean, lineColors: List<Int?> = emptyList(), spoken: List<IntRange> = emptyList()) {
 if ((text.isBlank() && second.isBlank()) || boxWidth == 0 || boxHeight == 0) return
 val context = LocalContext.current
 val family = remember(o.burnFont) { androidx.compose.ui.text.font.FontFamily(Fonts.typeface(context, o.burnFont)) }
 val vw = if (video.width > 0) video.width.toFloat() else 16f
 val vh = if (video.height > 0) video.height.toFloat() else 9f
 val scale = minOf(boxWidth / vw, boxHeight / vh)
 val rectW = vw * scale; val rectH = vh * scale
 val left = (boxWidth - rectW) / 2f; val top = (boxHeight - rectH) / 2f
 val density = androidx.compose.ui.platform.LocalDensity.current
 // The burn sizes text from the smaller video side; do the same on screen.
 val px = minOf(rectW, rectH) * SubtitleLook.sizes[1] * o.burnTextScale.coerceIn(0.5f, 1.8f)
 val wide = o.burnBox && o.burnBoxWide
 // A box per line (as burned): drawn behind each line, the overlap not darker.
 val perLine = o.burnBox && !o.burnBoxWide && !o.burnBoxOne
 var lines by remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
 val size = with(density) { px.toSp() }
 val outlined = !o.burnBox && android.graphics.Color.alpha(o.burnOutline) > 0
 val shadow = if (o.burnShadow && !o.burnBox) androidx.compose.ui.graphics.Shadow(Color(SubtitleLook.SHADOW),
  androidx.compose.ui.geometry.Offset(px * SubtitleLook.shadowX, px * SubtitleLook.shadowY), px * SubtitleLook.shadowBlur * 2f) else null
 val base = MaterialTheme.typography.bodyLarge.copy(fontSize = size, lineHeight = size * 1.2f, fontFamily = family, textDirection = TextDirection.Content, textAlign = TextAlign.Center)
 // Same text as the burn: first track, then the second track in its colour and size.
 val joined = listOf(text, second).filter { it.isNotBlank() }.joinToString("\n")
 fun styled(colored: Boolean) = buildAnnotatedString {
  if (colored && lineColors.any { it != null }) text.split('\n').forEachIndexed { k, line ->
   if (k > 0) append("\n")
   val c = lineColors.getOrNull(k)
   if (c != null) withStyle(SpanStyle(color = Color(c))) { append(line) } else append(line)
  } else append(text.takeIf { it.isNotBlank() } ?: "")
  // The word being spoken, in the karaoke colour.
  if (colored) for (r in spoken) if (r.last < text.length) addStyle(SpanStyle(color = Color(o.karaokeColor)), r.first, r.last + 1)
  if (second.isNotBlank()) {
   if (text.isNotBlank()) append("\n")
   withStyle(SpanStyle(fontSize = size * o.secondScale, color = if (colored) Color(o.secondColor) else Color.Unspecified)) { append(second) }
  }
 }
 val latest by rememberUpdatedState(o)
 Box(Modifier
  .layout { measurable, constraints ->
   // A wide box spans the whole frame, text centred.
   val placeable = measurable.measure(if (wide) androidx.compose.ui.unit.Constraints.fixedWidth(rectW.toInt().coerceAtLeast(1))
    else androidx.compose.ui.unit.Constraints(maxWidth = (rectW * SubtitleLook.maxWidth).toInt().coerceAtLeast(1)))
   val cx = left + (o.burnX + 1f) / 2f * rectW
   val cy = top + o.burnY * rectH
   val x = (cx - placeable.width / 2f).coerceIn(left, (left + rectW - placeable.width).coerceAtLeast(left))
   val y = (cy - placeable.height / 2f).coerceIn(top, (top + rectH - placeable.height).coerceAtLeast(top))
   layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(x.toInt(), y.toInt()) }
  }
  .then(if (draggable) Modifier.pointerInput(rectW, rectH) {
   detectDragGestures { change, drag ->
    change.consume()
    val current = latest
    Sessions.update { it.copy(options = it.options.copy(
     burnX = (current.burnX + drag.x / (rectW / 2f)).coerceIn(-1f, 1f),
     burnY = (current.burnY + drag.y / rectH).coerceIn(0f, 1f))) }
   }
  } else Modifier)
  .then(if (o.burnBox && !perLine) Modifier.background(Color(SubtitleLook.boxArgb(o.burnBoxColor, o.burnBoxAlpha)), if (wide) androidx.compose.ui.graphics.RectangleShape else RoundedCornerShape(6.dp)) else Modifier)
  .then(if (draggable) Modifier.border(1.dp, Color(0x99FFFFFF), RoundedCornerShape(6.dp)) else Modifier)
  .padding(horizontal = with(density) { (px * 0.35f).toDp() }, vertical = with(density) { (px * 0.15f).toDp() }),
  contentAlignment = Alignment.Center
 ) {
  if (joined.isNotBlank() && outlined)
   Text(styled(false), color = Color(o.burnOutline), style = base.copy(shadow = shadow, drawStyle = androidx.compose.ui.graphics.drawscope.Stroke(width = px * SubtitleLook.stroke, join = androidx.compose.ui.graphics.StrokeJoin.Round)))
  Text(styled(true), color = Color(o.burnColor), style = if (outlined) base else base.copy(shadow = shadow),
   onTextLayout = { lines = it },
   modifier = if (!perLine) Modifier else Modifier.drawBehind {
    val l = lines ?: return@drawBehind
    val pad = px * 0.35f
    // Same box as the burn: the line plus pad at the sides and 0.4 pad above and below.
    drawIntoCanvas { canvas ->
     canvas.saveLayer(androidx.compose.ui.geometry.Rect(-pad * 2f, -pad * 2f, this.size.width + pad * 2f, this.size.height + pad * 2f),
      androidx.compose.ui.graphics.Paint().apply { alpha = o.burnBoxAlpha.coerceIn(0f, 1f) })
     for (k in 0 until l.lineCount) {
      val left = l.getLineLeft(k); val right = l.getLineRight(k)
      if (right - left < 1f) continue
      drawRoundRect(Color(SubtitleLook.boxArgb(o.burnBoxColor, 1f)),
       topLeft = androidx.compose.ui.geometry.Offset(minOf(left, right) - pad, l.getLineTop(k) - pad * 0.4f),
       size = androidx.compose.ui.geometry.Size(kotlin.math.abs(right - left) + pad * 2f, l.getLineBottom(k) - l.getLineTop(k) + pad * 0.8f),
       cornerRadius = androidx.compose.ui.geometry.CornerRadius(pad * 0.5f))
     }
     canvas.restore()
    }
   })
 }
}

// ───────────────────────── Cue list & editor ─────────────────────────

@Composable private fun CueList(s: StudioState, modifier: Modifier, editable: Boolean, follow: Boolean = false, query: String = "", reviewOnly: Boolean = false, overlapOnly: Boolean = false, aiOnly: Boolean = false, readingOnly: Boolean = false, onSelect: (Long)->Unit, onRefine: ((Cue)->Unit)? = null) {
 val position = Playback.position.collectAsStateWithLifecycle()
 var editing by remember { mutableStateOf<Cue?>(null) }
 val list = rememberLazyListState()
 // Readability problems are listed (and explained on each line) only with their filter on.
 val readIssues = remember(s.cues, readingOnly, s.options.maxChars, s.options.language) { if (readingOnly) Readability.issues(s.cues, s.options.maxChars, Readability.language(s.options)) else emptyMap() }
 val shown = remember(s.cues, query, reviewOnly, overlapOnly, aiOnly, readIssues) { s.cues.withIndex().filter { (query.isEmpty() || it.value.text.contains(query, ignoreCase = true)) && (!reviewOnly || it.value.doubt.isNotEmpty()) && (!overlapOnly || it.value.overlap) && (!aiOnly || it.value.ai) && (!readingOnly || it.value.id in readIssues) } }
 val severalLanguages = remember(s.cues) { s.cues.mapTo(HashSet()) { it.lang }.count { it.isNotEmpty() } > 1 }
 val doubtColor = Color(0xFFFFC069)
 // While transcribing, keep the newest cue in view unless the user scrolled up.
 var seen by remember { mutableIntStateOf(s.cues.size) }
 LaunchedEffect(s.cues.size) {
  val lastVisible = list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
  if (s.running && query.isEmpty() && s.cues.isNotEmpty() && lastVisible >= seen - 2) followTo(list, s.cues.lastIndex)
  seen = s.cues.size
 }
 if (follow) {
  val timeline = remember(s.cues) { CueTimeline(s.cues) }
  val active by remember(timeline) { derivedStateOf { timeline.indexAt(position.value) } }
  LaunchedEffect(active) { if (active >= 0 && !list.isScrollInProgress) followTo(list, (active - 1).coerceAtLeast(0)) }
 }
 if(s.cues.isEmpty()) Box(modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
  Text(if(s.running) "تظهر المقاطع هنا أولاً بأول…" else "ستظهر الترجمة هنا بعد التفريغ.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
 }
 else LazyColumn(modifier.fillMaxWidth(),state=list,verticalArrangement=Arrangement.spacedBy(6.dp),contentPadding=PaddingValues(vertical=8.dp)) {
  items(shown,key={it.value.id}) { (i,c) ->
   val active by remember(c.startMs, c.endMs) {
    derivedStateOf { position.value >= c.startMs && position.value < c.endMs }
   }
   Surface(color=if(active)MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,shape=MaterialTheme.shapes.medium,modifier=Modifier.fillMaxWidth().clickable {onSelect(c.startMs)}) {
    Row(Modifier.padding(horizontal=12.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
     Column(Modifier.weight(1f)) {
      Row(verticalAlignment=Alignment.CenterVertically) {
       Text("${i+1}  ·  ${range(c.startMs,c.endMs)}"+(if(severalLanguages && c.lang.isNotEmpty()) "  ·  ${c.lang.uppercase()}" else "")+(if(c.refined) "  ·  مُحسّن" else ""),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.secondary)
       if(c.speaker>=0) { Spacer(Modifier.width(8.dp)); VoiceTag(s.speakers,c.speaker) }
       if(Speakers.isDialogue(c)) { Text(" ← ",style=MaterialTheme.typography.labelSmall); VoiceTag(s.speakers,c.speaker2) }
       if(c.overlap) Text("  ⇄ تداخل",style=MaterialTheme.typography.labelSmall,color=doubtColor)
       if(c.ai) Text("  ✦ مصحّح",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.tertiary)
       readIssues[c.id]?.let { found -> Text("  ⏱ "+found.joinToString("·") { if(it==Readability.Issue.FAST) "${it.label} ${Readability.cps(c).roundToInt()} ح/ث" else it.label },
        style=MaterialTheme.typography.labelSmall,color=doubtColor) }
      }
      // Each line follows its own script: English left-to-right, Arabic right-to-left.
      // Words the model was unsure about are underlined in amber for review.
      Text(if(c.doubt.isEmpty()) androidx.compose.ui.text.AnnotatedString(c.text) else highlightDoubt(c, doubtColor),style=MaterialTheme.typography.bodyLarge.copy(textDirection=TextDirection.Content),modifier=Modifier.fillMaxWidth())
     }
     if(editable) TextButton(onClick={editing=c},enabled=!s.running) {Text("تعديل")}
    }
   }
  }
 }
 editing?.let { c -> CueEditor(c,s.speakers,onDismiss={editing=null},onSave={Sessions.edit(it);editing=null},onDelete={Sessions.delete(c.id);editing=null},onMerge={Sessions.merge(c.id);editing=null},canMerge=s.cues.lastOrNull()?.id!=c.id,
  onRefine=onRefine?.let { f -> { editing=null; f(c) } }) }
}
/** Scrolls the list to [index] (kept inside the list); a list with no room to scroll is left as it is. */
private suspend fun followTo(list: androidx.compose.foundation.lazy.LazyListState, index: Int) {
 val count = list.layoutInfo.totalItemsCount
 if (count == 0 || list.layoutInfo.viewportSize.height <= 0) return
 try { list.animateScrollToItem(index.coerceIn(0, count - 1)) } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
}
private fun highlightDoubt(c: Cue, color: Color) = buildAnnotatedString {
 val doubt = c.doubt.toHashSet()
 var last = 0
 Regex("\\S+").findAll(c.text).forEachIndexed { index, m ->
  append(c.text.substring(last, m.range.first))
  if (index in doubt) withStyle(SpanStyle(color = color, textDecoration = TextDecoration.Underline)) { append(m.value) } else append(m.value)
  last = m.range.last + 1
 }
 append(c.text.substring(last))
}
@Composable private fun CueEditor(c: Cue,speakers: List<Speaker>,onDismiss:()->Unit,onSave:(Cue)->Unit,onDelete:()->Unit,onMerge:()->Unit,canMerge: Boolean,onRefine: (()->Unit)? = null) {
 var text by remember(c.id) { mutableStateOf(c.text) }; var start by remember(c.id) { mutableStateOf(Srt.time(c.startMs)) }; var end by remember(c.id) { mutableStateOf(Srt.time(c.endMs)) }
 var voice by remember(c.id) { mutableIntStateOf(c.speaker) }; var voice2 by remember(c.id) { mutableIntStateOf(if(Speakers.isDialogue(c)) c.speaker2 else -1) }
 val a=Srt.parse(start);val b=Srt.parse(end);val valid=a!=null&&b!=null&&b>a&&text.isNotBlank()
 val known = remember(speakers, c.id) { (speakers.map { it.id } + c.speaker + c.speaker2).filter { it>=0 }.distinct().sorted() }
 val fresh = (known + (-1)).max() + 1
 AlertDialog(onDismissRequest=onDismiss,title={Text("تعديل المقطع")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
  OutlinedTextField(value=text,onValueChange={text=it},label={Text("النص")},textStyle=LocalTextStyle.current.copy(textDirection=TextDirection.Content))
  if(c.before.isNotEmpty()) Surface(color=MaterialTheme.colorScheme.surfaceVariant,shape=RoundedCornerShape(8.dp)) {
   Column(Modifier.padding(8.dp)) {
    Text("قبل تصحيح المساعد:",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    Text(c.before,style=MaterialTheme.typography.bodyMedium.copy(textDirection=TextDirection.Content))
    TextButton(onClick={ Sessions.restore(c.id); onDismiss() }) { Text("استرجاع النص الأصلي") }
   }
  }
  TimeField("البداية",start,{start=it}); TimeField("النهاية",end,{end=it})
  if(known.isNotEmpty() || c.speaker>=0) {
   Text(if(voice2>=0) "الصوت الأول" else "المتحدث",style=MaterialTheme.typography.bodyMedium)
   VoicePicker(speakers,known,fresh,voice) { voice=it }
   if(voice2>=0) {
    val w = Speakers.words(c.text)
    Text("الصوت الثاني · من «${w.getOrNull(c.turn) ?: ""}»",style=MaterialTheme.typography.bodyMedium)
    VoicePicker(speakers,known,fresh,voice2) { voice2=it }
    TextButton(onClick={ voice2=-1 }) { Text("مقطع بصوت واحد") }
   }
  }
  if(!valid) Text("الصيغة HH:MM:SS,mmm والنهاية بعد البداية.",color=MaterialTheme.colorScheme.error)
  Row { TextButton(onClick=onDelete) { Text("حذف",color=MaterialTheme.colorScheme.error) }; TextButton(onClick=onMerge,enabled=canMerge) {Text("دمج مع التالي")} }
  if(onRefine!=null) OutlinedButton(onClick=onRefine,modifier=Modifier.fillMaxWidth()) { Text("إعادة تفريغه بنموذج أكبر") }
 }},confirmButton={TextButton(enabled=valid,onClick={
  val r=c.revised(text.trim(),a!!,b!!)
  val dialogue=voice2>=0 && voice2!=voice && r.turn>0
  onSave(r.copy(speaker=voice,speaker2=if(dialogue) voice2 else -1,turn=if(dialogue) r.turn else 0)) }){Text("حفظ")}},dismissButton={TextButton(onClick=onDismiss){Text("إلغاء")}})
}
// ───────────────────────── Context assistant ─────────────────────────

@Composable private fun AssistantDialog(s: StudioState, onDismiss: ()->Unit, onModels: ()->Unit, onNotes: ()->Unit) {
 val context = LocalContext.current
 val assistants by Models.assistants.collectAsStateWithLifecycle()
 val transfers by Models.transfers.collectAsStateWithLifecycle()
 val state by Assistant.state.collectAsStateWithLifecycle()
 val installed = assistants.isNotEmpty()
 val spec = Models.spec(Assistant.MODEL)
 val doubtful = s.cues.count { it.doubt.isNotEmpty() }
 var onlyDoubtful by rememberSaveable { mutableStateOf(true) }
 val busy = s.running || state.running
 AlertDialog(onDismissRequest=onDismiss,title={Text("المساعد الذكي")},text={
  Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
   Hint("نموذج لغوي على جهازك يقرأ الترجمة كاملة، فيفهم الموضوع والأسماء ويصحح الكلمات التي سمعها نموذج التفريغ خطأ. لا يترجم ولا يعيد الصياغة، ولا يرسل شيئاً خارج الجوال.")
   if(!installed) {
    val t = transfers[Assistant.MODEL]
    Text("يحتاج تنزيل النموذج مرة واحدة (${spec?.size ?: "~2.5 GB"}).",style=MaterialTheme.typography.bodyMedium)
    if(t?.busy==true) { LinearProgressIndicator(progress={t.progress},modifier=Modifier.fillMaxWidth()); Text(t.message,style=MaterialTheme.typography.bodySmall) }
    else Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
     Button(enabled=spec!=null,onClick={ spec?.let(Models::download) }) { Text("تنزيل الآن") }
     TextButton(onClick=onModels) { Text("تبويب النماذج") }
    }
   } else {
    Text("تصحيح الكلمات بالسياق",style=MaterialTheme.typography.titleSmall)
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
     FilterChip(selected=onlyDoubtful,onClick={onlyDoubtful=true},label={Text("المشكوك فيها · $doubtful")})
     FilterChip(selected=!onlyDoubtful,onClick={onlyDoubtful=false},label={Text("كل الترجمة · ${s.cues.size}")})
    }
    Hint(if(onlyDoubtful) "الأسرع: يراجع المقاطع التي فيها كلمات مسطّرة فقط، مع ما قبلها وبعدها للسياق." else "يراجع كل المقاطع. أبطأ (دقائق لكل 10 دقائق فيديو) لكنه يلتقط أخطاء لم يشك فيها النموذج.")
    Button(enabled=!busy && s.cues.isNotEmpty() && (!onlyDoubtful || doubtful>0),onClick={ Assistant.start(context,AssistantService.MODE_FIX,onlyDoubtful); onDismiss() },modifier=Modifier.fillMaxWidth()) { Text("ابدأ التصحيح") }
    Hint("لا يتغير شيء قبل موافقتك: تظهر الاقتراحات كلمة بكلمة (القديم بالأحمر والجديد بالأخضر) لتقبلها أو ترفضها. المقبول يُعلَّم «✦ مصحّح» ويمكن استرجاعه.")
    HorizontalDivider()
    Text("ملاحظات للمترجم",style=MaterialTheme.typography.titleSmall)
    Hint("ملف نصي: موضوع الفيديو، المتحدثون، الأسماء والمصطلحات بكتابتها الصحيحة، والعبارات العامية مع معناها بالفصحى والإنجليزية. يساعد برنامج الترجمة عندك على ترجمة أدق.")
    Button(enabled=!busy && s.cues.isNotEmpty(),onClick={ Assistant.start(context,AssistantService.MODE_NOTES); onDismiss() },modifier=Modifier.fillMaxWidth()) { Text("اكتب الملاحظات") }
    if(state.notes!=null) TextButton(onClick=onNotes) { Text("عرض آخر ملاحظات") }
    if(s.running) Text("انتظر انتهاء التفريغ.",color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
   }
  }
 },confirmButton={TextButton(onClick=onDismiss){Text("إغلاق")}})
}

/** Each correction the assistant proposes, shown as before → after with the changed
 * words marked; accept or reject one by one or all at once. Nothing changes until accepted. */
@Composable private fun SuggestionsDialog(s: StudioState, onDismiss: ()->Unit, onPlay: (Long)->Unit) {
 val index = remember(s.cues) { s.cues.withIndex().associate { it.value.id to it } }
 val removedColor = Color(0xFFFF8A80); val addedColor = Color(0xFF7CFC9A)
 LaunchedEffect(s.suggestions.isEmpty()) { if (s.suggestions.isEmpty()) onDismiss() }
 // Two tabs: corrections of written words, and new speech (words that were not written), which
 // is where a model can invent words, so it is listened to one by one.
 val kinds = remember(s.suggestions) { s.suggestions.associate { it.cueId to SuggestionKind.of(it.before, it.after) } }
 val fixes = remember(s.suggestions, kinds) { s.suggestions.filter { kinds[it.cueId]?.newSpeech != true } }
 val fresh = remember(s.suggestions, kinds) { s.suggestions.filter { kinds[it.cueId]?.newSpeech == true } }
 var newTab by rememberSaveable { mutableStateOf(false) }
 LaunchedEffect(fixes.isEmpty(), fresh.isEmpty()) { if (newTab && fresh.isEmpty() && fixes.isNotEmpty()) newTab = false else if (!newTab && fixes.isEmpty() && fresh.isNotEmpty()) newTab = true }
 val shown = if (newTab) fresh else fixes
 AlertDialog(onDismissRequest=onDismiss,title={Text("الاقتراحات · ${s.suggestions.size}")},text={
  Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
   TabRow(selectedTabIndex = if (newTab) 1 else 0, containerColor = Color.Transparent) {
    Tab(selected = !newTab, onClick = { newTab = false }, text = { Text("تصحيحات · ${fixes.size}") })
    Tab(selected = newTab, onClick = { newTab = true }, text = { Text("كلام جديد · ${fresh.size}") })
   }
   Hint(if (newTab) "كلمات ما كانت مكتوبة. ممكن تكون كلام ضايع لقاه النموذج، وممكن تكون مختلقة من موسيقى أو أصوات: اسمع كل وحدة قبل ما تقبلها."
    else "كلمات مكتوبة تغيّرت أو انحذفت. غالباً تصليح، وكل وحدة تقدر تسمعها.")
   if (shown.isNotEmpty()) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
    Button(onClick={ Sessions.acceptSuggestions(shown.map { it.cueId }.toSet()) },modifier=Modifier.weight(1f)) { Text(if (newTab) "قبول كل الجديد" else "قبول كل التصحيحات") }
    OutlinedButton(onClick={ Sessions.rejectSuggestions(shown.map { it.cueId }.toSet()) },modifier=Modifier.weight(1f)) { Text("رفض الكل") }
   }
   if (shown.isEmpty()) Text(if (newTab) "ما فيه كلام جديد." else "ما فيه تصحيحات.", style=MaterialTheme.typography.bodyMedium, color=MaterialTheme.colorScheme.onSurfaceVariant, modifier=Modifier.padding(vertical=12.dp))
   LazyColumn(Modifier.heightIn(max=420.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
    items(shown,key={it.cueId}) { sug ->
     val kind = kinds[sug.cueId]
     val at = if (sug.isRange) null else index[sug.cueId]
     val first = if (sug.isRange) Refine.inside(s.cues, sug.start, sug.end).firstOrNull() else null
     val a = Speakers.words(sug.before); val b = Speakers.words(sug.after)
     val (removed, added) = remember(sug) { Proofread.changed(a, b) }
     fun marked(words: List<String>, changed: Set<Int>, color: Color, strike: Boolean) = buildAnnotatedString {
      words.forEachIndexed { i, w ->
       if (i > 0) append(" ")
       if (i in changed) withStyle(SpanStyle(color=color,fontWeight=FontWeight.Bold,textDecoration=if(strike) TextDecoration.LineThrough else null)) { append(w) } else append(w)
      }
     }
     Surface(color=MaterialTheme.colorScheme.surfaceVariant,shape=RoundedCornerShape(10.dp)) {
      Column(Modifier.fillMaxWidth().padding(10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
       Text(when {
        sug.isRange -> range(sug.start, sug.end) + "  ·  " + sug.model + (first?.let { f -> "  ·  من المقطع ${s.cues.indexOf(f)+1}" } ?: "")
        at != null -> "${at.index+1}  ·  ${range(at.value.startMs,at.value.endMs)}"
        else -> "مقطع حُذف" },style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.secondary)
       if (kind != null && kind.newSpeech) Text("+ ${kind.added} كلمة جديدة" + (if (kind.corrects) " · + تصحيح" else ""),style=MaterialTheme.typography.labelSmall,color=addedColor)
       if (a.isEmpty()) Text("لم يكن هنا كلام مكتوب",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
       else Text(marked(a,removed,removedColor,true),style=MaterialTheme.typography.bodyMedium.copy(textDirection=TextDirection.Content))
       Text(marked(b,added,addedColor,false),style=MaterialTheme.typography.bodyLarge.copy(textDirection=TextDirection.Content))
       Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
        Button(enabled=sug.isRange || at!=null,onClick={ Sessions.acceptSuggestions(setOf(sug.cueId)) },contentPadding=PaddingValues(horizontal=14.dp)) { Text("✓ قبول") }
        OutlinedButton(onClick={ Sessions.rejectSuggestions(setOf(sug.cueId)) },contentPadding=PaddingValues(horizontal=14.dp)) { Text("✕ رفض") }
        val playAt = if (sug.isRange) sug.start else at?.value?.startMs
        if(playAt!=null) TextButton(onClick={ onPlay(playAt) }) { Text("▶ سماع") }
       }
      }
     }
    }
   }
  }
 },confirmButton={TextButton(onClick=onDismiss){Text("لاحقاً")}})
}

@Composable private fun NotesDialog(notes: String, uri: Uri?, onDismiss: ()->Unit) {
 val context = LocalContext.current
 AlertDialog(onDismissRequest=onDismiss,title={Text("ملاحظات للمترجم")},text={
  Text(notes,modifier=Modifier.heightIn(max=420.dp).verticalScroll(rememberScrollState()),style=MaterialTheme.typography.bodyMedium.copy(textDirection=TextDirection.Content))
 },confirmButton={Row {
  TextButton(onClick={ (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Notes",notes)); Toast.makeText(context,"نُسخت",Toast.LENGTH_SHORT).show() }) { Text("نسخ") }
  if(uri!=null) TextButton(onClick={ context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"مشاركة الملاحظات")) }) { Text("مشاركة") }
  TextButton(onClick=onDismiss) { Text("إغلاق") }
 }})
}

// ───────────────────────── Speakers ─────────────────────────

@Composable private fun VoiceDot(color: Int, size: androidx.compose.ui.unit.Dp = 10.dp) =
 Box(Modifier.size(size).background(Color(color), androidx.compose.foundation.shape.CircleShape).border(1.dp, Color(0x55000000), androidx.compose.foundation.shape.CircleShape))
@Composable private fun VoiceTag(speakers: List<Speaker>, id: Int) {
 Row(verticalAlignment=Alignment.CenterVertically) {
  VoiceDot(Speakers.color(speakers,id),8.dp); Spacer(Modifier.width(4.dp))
  Text(Speakers.name(speakers,id),style=MaterialTheme.typography.labelSmall,maxLines=1)
 }
}
@Composable private fun VoicePicker(speakers: List<Speaker>, known: List<Int>, fresh: Int, selected: Int, onPick: (Int)->Unit) {
 Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
  known.forEach { id -> FilterChip(selected=selected==id,onClick={onPick(id)},leadingIcon={VoiceDot(Speakers.color(speakers,id))},label={Text(Speakers.name(speakers,id))}) }
  val isNew = selected>=0 && selected !in known
  FilterChip(selected=isNew,onClick={onPick(fresh)},label={Text(if(isNew) Speakers.defaultName(selected) else "+ متحدث جديد")})
 }
}
/** Voices of the project with their share of speech; tap to rename or recolour. */
@Composable private fun SpeakerBar(s: StudioState, onEdit: ()->Unit) {
 val talk = remember(s.cues) { s.cues.filter { it.speaker>=0 }.groupBy { it.speaker }.mapValues { e -> e.value.sumOf { it.endMs-it.startMs } } }
 val total = talk.values.sum().coerceAtLeast(1)
 Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
  s.speakers.filter { it.id in talk }.forEach { v ->
   AssistChip(onClick=onEdit,leadingIcon={VoiceDot(v.color)},label={Text("${v.name} · ${talk[v.id]!!*100/total}%",maxLines=1)})
  }
  TextButton(enabled=!s.running,onClick=onEdit) { Text("المتحدثون") }
 }
}
@Composable private fun SpeakersDialog(s: StudioState, onDismiss: ()->Unit, onDetect: ()->Unit) {
 val o = s.options
 fun set(f: (Options)->Options) = Sessions.update { it.copy(options=f(it.options)) }
 var mergeFrom by remember { mutableStateOf<Int?>(null) }
 val talk = remember(s.cues) { s.cues.filter { it.speaker>=0 }.groupBy { it.speaker }.mapValues { e -> e.value.sumOf { it.endMs-it.startMs } } }
 AlertDialog(onDismissRequest=onDismiss,title={Text("المتحدثون")},text={
  Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
   if(s.speakers.isEmpty()) Hint("لم يُميَّز المتحدثون بعد.")
   s.speakers.forEach { v ->
    var name by remember(v.id) { mutableStateOf(v.name) }
    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
     Row(verticalAlignment=Alignment.CenterVertically) {
      OutlinedTextField(value=name,onValueChange={ name=it; Sessions.renameSpeaker(v.id,it) },singleLine=true,modifier=Modifier.weight(1f),
       label={Text("${Models.duration((talk[v.id]?:0L)/1000)} من الكلام")},leadingIcon={VoiceDot(v.color,14.dp)})
      if(s.speakers.size>1) TextButton(onClick={ mergeFrom=v.id }) { Text("دمج") }
     }
     Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
      Speakers.palette.forEach { c ->
       Box(Modifier.size(26.dp).background(Color(c),androidx.compose.foundation.shape.CircleShape)
        .border(if(c==v.color) 3.dp else 1.dp,if(c==v.color) MaterialTheme.colorScheme.primary else Color(0x55000000),androidx.compose.foundation.shape.CircleShape)
        .clickable { Sessions.recolorSpeaker(v.id,c) })
      }
     }
    }
   }
   HorizontalDivider()
   Text("الظهور في الترجمة",style=MaterialTheme.typography.bodyMedium)
   Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
    listOf(Speakers.STYLE_NONE to "بدون",Speakers.STYLE_DASHES to "شرطة الحوار",Speakers.STYLE_NAMES to "الأسماء").forEach { (v,label) ->
     FilterChip(selected=o.speakerStyle==v,onClick={ set { it.copy(speakerStyle=v) } },label={Text(label)}) }
   }
   Toggle("لون لكل متحدث في الحرق","في المعاينة والحرق وملف ASS. ملفات SRT تبقى بلا ألوان لتعمل في كل البرامج.",o.speakerColors,true) { v -> set { it.copy(speakerColors=v) } }
   Hint("الدمج: إذا قسّم التمييز شخصاً واحداً إلى صوتين. وفي «تعديل» أي مقطع تقدر تغيّر متحدثه.")
  }
 },confirmButton={TextButton(onClick=onDismiss){Text("تم")}},dismissButton={Row {
  TextButton(enabled=!s.running,onClick=onDetect){Text("إعادة التمييز")}
  if(s.speakers.isNotEmpty()) TextButton(enabled=!s.running,onClick={ Sessions.clearSpeakers(); onDismiss() }){Text("إزالة",color=MaterialTheme.colorScheme.error)}
 }})
 mergeFrom?.let { from -> AlertDialog(onDismissRequest={mergeFrom=null},title={Text("دمج «${Speakers.name(s.speakers,from)}» مع…")},text={
  Column { s.speakers.filter { it.id!=from }.forEach { v -> TextButton(onClick={ Sessions.mergeSpeakers(from,v.id); mergeFrom=null }) { VoiceDot(v.color); Spacer(Modifier.width(8.dp)); Text(v.name) } } }
 },confirmButton={TextButton(onClick={mergeFrom=null}){Text("إلغاء")}}) }
}

@Composable private fun TimeField(label: String,value: String,onChange:(String)->Unit) {
 Column {
  OutlinedTextField(value=value,onValueChange=onChange,label={Text(label)},singleLine=true,textStyle=LocalTextStyle.current.copy(textDirection=TextDirection.Ltr))
  Row { TextButton(onClick={Srt.parse(value)?.let {onChange(Srt.time((it-100).coerceAtLeast(0)))}}) {Text("−100 ms")}; TextButton(onClick={Srt.parse(value)?.let {onChange(Srt.time(it+100))}}) {Text("+100 ms")} }
 }
}

// ───────────────────────── Models ─────────────────────────

@Composable private fun ModelsScreen(modifier: Modifier, s: StudioState) {
 val context = LocalContext.current
 val files by Models.files.collectAsStateWithLifecycle(); val transfers by Models.transfers.collectAsStateWithLifecycle()
 val assistants by Models.assistants.collectAsStateWithLifecycle()
 val importer=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {it?.let(Models::importLocal)}
 var delete by remember {mutableStateOf<String?>(null)}
 val tools by Models.tools.collectAsStateWithLifecycle()
 val specs=Models.catalog+ModernCatalog.packs.map { it.spec }+ModernCatalog.usableTools.map { it.spec }+files.filter { f->Models.spec(f)==null }.map {ModelSpec(it,it.removePrefix("ggml-").removeSuffix(".bin"),"محلي")}+
  assistants.filter { f->Models.catalog.none {it.file==f} }.map { ModelSpec(it,it.removeSuffix(".gguf"),"محلي",ModelGroup.Assistant) }
 // Folded by group so the list opens short; a group opens by itself the first time it holds the
 // model in use, and otherwise remembers whatever the user last chose for it.
 val expandedGroups = remember { mutableStateMapOf<String, Boolean>() }
 LazyColumn(modifier.padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(10.dp),contentPadding=PaddingValues(vertical=12.dp)) {
  item { BatteryBanner() }
  item {
   Text("للإنجليزي جرّب Parakeet Ultra. للعربي اختر Small للسرعة أو Large v3 Turbo للدقة. بعد الاختيار ارجع إلى «تفريغ». للروسي يتوفر Turbo ونموذج مخصص.",style=MaterialTheme.typography.bodyMedium)
   Spacer(Modifier.height(6.dp))
   OutlinedButton(onClick={importer.launch(arrayOf("application/octet-stream","*/*"))}){Text("استيراد نموذج .bin أو .gguf من الجهاز")}
  }
  if(files.isNotEmpty()) item(key="bench") {
   var benchOpen by rememberSaveable { mutableStateOf(false) }
   TextButton(onClick={benchOpen=!benchOpen}) { Text(if(benchOpen) "إخفاء اختبار السرعة" else "اختبار سرعة النماذج ▾") }
   if(benchOpen || s.running) SpeedTest(s)
  }
  ModelGroup.entries.forEach { group ->
   // The context assistant is retired from the menus; an installed one stays listed so it can be deleted.
   val inGroup = specs.filter { it.group == group && (group != ModelGroup.Assistant || it.file in assistants) }
   if (inGroup.isEmpty()) return@forEach
   val isOpen = expandedGroups[group.name] ?: inGroup.any { it.file == s.selectedModel }
   item(key="h-${group.name}") {
    Column(Modifier.padding(top=8.dp).fillMaxWidth().clickable { expandedGroups[group.name] = !isOpen }) {
     Row(verticalAlignment=Alignment.CenterVertically) {
      Text(group.title,style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.primary,modifier=Modifier.weight(1f))
      Text("${inGroup.size}",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.padding(end=6.dp))
      Text(if(isOpen) "▴" else "▾",color=MaterialTheme.colorScheme.primary)
     }
     Text(group.note,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
   }
   if (!isOpen) return@forEach
   items(inGroup,key={it.file}) { m ->
    val t=transfers[m.file];val installed=m.file in files || m.file in assistants || m.file in tools;val selected=s.selectedModel==m.file
    Card(Modifier.fillMaxWidth(),colors=if(selected) CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors()) {
     Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
      Row(verticalAlignment=Alignment.CenterVertically) {
       Text(m.label,fontWeight=FontWeight.SemiBold,modifier=Modifier.weight(1f))
       if(m.recommended) Text("موصى به",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.secondary)
      }
      if(m.note.isNotBlank()) Text(m.note,style=MaterialTheme.typography.bodySmall)
      ModernCatalog.supportedLanguages(m.file)?.let { Explain("اللغات المدعومة",it) }
      Text("${m.size} · ${m.file}",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
      if(t?.busy==true) {
       if(t.progress>0) LinearProgressIndicator(progress={t.progress},modifier=Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
       Text(t.message,style=MaterialTheme.typography.bodySmall)
       TextButton(onClick={Models.cancel(m.file)}){Text("إلغاء")}
      } else if(installed) Row {
       if(Models.isAssistant(m.file)) Text("مثبّت · من «حفظ ومشاركة» ← «المساعد الذكي»",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary,modifier=Modifier.align(Alignment.CenterVertically).padding(end=12.dp))
       else if(m.file in tools) Text("مثبّت · يشتغل بعد التفريغ",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary,modifier=Modifier.align(Alignment.CenterVertically).padding(end=12.dp))
       else if(selected) Text("المستخدم الآن",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary,modifier=Modifier.align(Alignment.CenterVertically).padding(end=12.dp))
       else TextButton(enabled=!s.running,onClick={Models.select(m.file)}){Text("استخدام")}
       TextButton(enabled=!s.running,onClick={delete=m.file}){Text("حذف")}
      } else {
       t?.message?.takeIf {it.isNotBlank()}?.let {Text(it,style=MaterialTheme.typography.bodySmall)}
       val partial=Models.partialBytes(m.file)
       if(m.browser && m.url!=null) {
        // Files in the app's own private GitHub releases: the browser (signed in) downloads them.
        Text("صفحة التطبيق في GitHub خاصة، فالتطبيق ما يقدر ينزّله بنفسه: نزّله بالمتصفح، وبعد ما يخلص اضغط «استيراد الملف» واختره من التنزيلات.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
         Button(onClick={ runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(m.url))) } }){Text("تنزيل بالمتصفح")}
         OutlinedButton(onClick={importer.launch(arrayOf("application/octet-stream","*/*"))}){Text("استيراد الملف")}
        }
       } else if(m.url!=null || ModernCatalog.get(m.file)!=null) Button(onClick={Models.download(m)}){Text(if(partial>0) "متابعة التنزيل (${partial/1048576} MB)" else "تنزيل")}
       // The app's own page on GitHub can be private: then only the browser, signed in, opens it.
       if(ModernCatalog.isTool(m.file) && t?.message.orEmpty().contains("GitHub")) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick={ runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(m.url))) } }){Text("تنزيل بالمتصفح")}
        OutlinedButton(onClick={importer.launch(arrayOf("application/x-tar","application/octet-stream","*/*"))}){Text("استيراد الملف")}
       }
      }
     }
    }
   }
  }
 }
 delete?.let {name->AlertDialog(onDismissRequest={delete=null},title={Text("حذف النموذج؟")},text={Text(name)},confirmButton={TextButton(onClick={Models.delete(name);delete=null}){Text("حذف")}},dismissButton={TextButton(onClick={delete=null}){Text("إلغاء")}})}
}

/** Speed test on this phone: every installed model on the same 30 s of the open file, with the
 * real speed and what each model wrote (to compare accuracy too). */
@Composable private fun SpeedTest(s: StudioState) {
 val context = LocalContext.current
 LaunchedEffect(Unit) { Bench.load(context) }
 val results by Bench.results.collectAsStateWithLifecycle()
 val testing = s.running && s.status.startsWith("اختبار السرعة")
 Card(Modifier.fillMaxWidth()) {
  Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
   Text("اختبار السرعة على جوالك",style=MaterialTheme.typography.titleSmall)
   Hint("يفرّغ نفس 30 ثانية من الملف المفتوح بكل نموذج مثبت وبإعداداتك الحالية، ويعطيك السرعة الحقيقية ونص كل نموذج لتقارن الدقة. ×4 يعني دقيقة الصوت تتفرغ في ربع دقيقة.")
   if(results.isNotEmpty()) {
    Hint("آخر اختبار: ${Bench.source}")
    results.sortedByDescending { it.speed }.forEach { r ->
     Surface(color=MaterialTheme.colorScheme.surfaceVariant,shape=RoundedCornerShape(10.dp),modifier=Modifier.fillMaxWidth()) {
      Column(Modifier.padding(10.dp),verticalArrangement=Arrangement.spacedBy(2.dp)) {
       Row(verticalAlignment=Alignment.CenterVertically) {
        Text(Models.label(r.model),style=MaterialTheme.typography.bodyMedium,fontWeight=FontWeight.SemiBold,modifier=Modifier.weight(1f))
        Text(if(r.error.isNotEmpty()) "تعذّر" else String.format(java.util.Locale.US,"×%.1f",r.speed),style=MaterialTheme.typography.titleSmall,color=MaterialTheme.colorScheme.primary)
       }
       if(r.error.isNotEmpty()) Text(r.error,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.error)
       else {
        Text("التجهيز ${Models.duration(r.loadMs/1000)} · 10 دقائق كلام ≈ ${Models.duration(r.estimateSeconds(10))}",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        if(r.details.isNotBlank()) Explain("تفاصيل القياس",r.details)
        Text(r.text.ifBlank { "(لم يكتب شيئاً)" },style=MaterialTheme.typography.bodySmall.copy(textDirection=TextDirection.Content),maxLines=3,overflow=TextOverflow.Ellipsis)
       }
      }
     }
    }
   }
   if(testing) {
    Text(s.status,style=MaterialTheme.typography.bodySmall)
    LinearProgressIndicator(progress={s.progress/100f},modifier=Modifier.fillMaxWidth())
    OutlinedButton(onClick={ context.startService(Intent(context,TranscriptionService::class.java).setAction(TranscriptionService.ACTION_CANCEL)) },modifier=Modifier.fillMaxWidth()) { Text("إيقاف الاختبار") }
   } else {
    OutlinedButton(enabled=!s.running,onClick={start(context,null,bench=true,benchmarkSuite=true)},modifier=Modifier.fillMaxWidth()) { Text("اختبار العينة المرجعية · الدقة والسرعة") }
    Button(enabled=!s.running && s.uri!=null,onClick={ start(context,null,bench=true) },modifier=Modifier.fillMaxWidth()) { Text(if(results.isEmpty()) "ابدأ الاختبار" else "أعد الاختبار") }
    if(results.isNotEmpty()) TextButton(enabled=!s.running,onClick={ Bench.clear(context) },modifier=Modifier.fillMaxWidth()) { Text("مسح نتائج الاختبار") }
    if(s.uri==null) Hint("افتح ملف فيديو أو صوت في تبويب التفريغ أولاً.")
    else if(s.running) Hint("انتظر انتهاء العمل الجاري.")
   }
  }
 }
}

// ───────────────────────── Settings ─────────────────────────

@Composable private fun TurboChipCard(s: StudioState) {
 val c=LocalContext.current
 val full=WhisperChip.full(s.selectedModel)
 val title=if(full) "Large V3" else "Turbo"
 val scope=rememberCoroutineScope()
 var ready by remember(full) { mutableStateOf(WhisperChip.ready(c,full)) }
 var active by remember(s.running) { mutableStateOf(WhisperChip.enabled(c)) }
 var busy by remember { mutableStateOf(false) }
 var msg by remember { mutableStateOf("") }
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
  if(uri!=null && !busy && !s.running) {
   busy=true;msg="جارٍ فحص الحزمة…"
   scope.launch {
    try {
     withContext(Dispatchers.IO) { WhisperChip.install(c,uri,full) }
     ready=true;msg="تم التحقق من الملفات. فعّل الخيار ثم جرّب اختبار السرعة."
    } catch(e:Exception) {msg="تعذّر استيراد الحزمة. تحقق من المساحة والملف. "+e.message.orEmpty().take(90)}
    finally {busy=false}
   }
  }
 }
 Card(Modifier.fillMaxWidth()) {
  Column(Modifier.padding(12.dp)) {
   Toggle("تسريع Whisper $title التجريبي","للتفريغ الأساسي على S23 Ultra. قارن السرعة مع إيقاف الخيار وراجع تقرير الجودة.",active && ready,ready && !busy && !s.running) {v->WhisperChip.enable(c,v);active=v}
   if(!ready) {
    Hint("نزّل الحزمة من GitHub بعد تسجيل الدخول، ثم استورد ZIP بدون فك الضغط. تحتاج مساحة إضافية.")
    TextButton(enabled=!busy,onClick={runCatching {c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(if(full) "https://github.com/mhmd99123-eng/WhisperStudio/actions/runs/52110770592/artifacts/17978116757" else "https://github.com/mhmd99123-eng/WhisperStudio/actions/runs/52110770592/artifacts/17977147062")))}.onFailure{msg="افتح الرابط في المتصفح"}}){ Text("تنزيل حزمة $title") }
    OutlinedButton(enabled=!busy && !s.running,onClick={picker.launch(arrayOf("*/*"))}){Text("استيراد ZIP")}
   }
   
   if(ready) TextButton(enabled=!busy && !s.running,onClick={
    busy=true
    scope.launch {
     try {
      withContext(Dispatchers.IO) { WhisperChip.remove(c,full) }
      ready=WhisperChip.ready(c,full)
      if(!ready){ WhisperChip.enable(c,false);active=false;msg="أزيلت حزمة التسريع فقط" }
     } finally { busy=false }
    }
   }){Text("إزالة حزمة التسريع فقط")}
   if(msg.isNotBlank()) Hint(msg)
  }
 }
}

@Composable private fun SettingsScreen(s: StudioState, modifier: Modifier, onModels: ()->Unit) {
 val context = LocalContext.current
 val files by Models.files.collectAsStateWithLifecycle()
 val o = s.options
 val enabled = !s.running
 fun set(f: (Options)->Options) = Sessions.update { it.copy(options=f(it.options)) }
 var pickLanguage by remember { mutableStateOf(false) }
 var pickModel by remember { mutableStateOf(false) }
 Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
  if(s.running) Text("الإعدادات مقفلة أثناء التفريغ.",color=MaterialTheme.colorScheme.secondary,style=MaterialTheme.typography.bodySmall)
  Section("النموذج واللغة", startOpen = true) {
   SettingRow("النموذج", if(s.selectedModel.isBlank()) "لم يُختر" else Models.label(s.selectedModel)) {
    Box {
     TextButton(enabled=enabled,onClick={ if(files.isEmpty()) onModels() else pickModel=true }) { Text(if(files.isEmpty()) "تنزيل" else "تغيير") }
     DropdownMenu(expanded=pickModel,onDismissRequest={pickModel=false}) {
      files.forEach { f -> DropdownMenuItem(text={Text(Models.label(f))},onClick={ Models.select(f); pickModel=false }) }
     }
    }
   }
   if(Models.isParakeet(s.selectedModel)) {
    Hint("يكتب Ultra الكلام بلغته الأصلية. يمكن اختيار Qwen3-ASR أو نموذج Whisper متعدد اللغات للعربية.")
    Toggle(Gaps.LABEL,GAP_HINT,o.gapFill,enabled) { v -> set { it.copy(gapFill=v) } }
   }
   val fixed=o.language !in setOf("auto","multi")
   val policy=if(fixed) 2 else if(o.languages.isNotEmpty()) 1 else 0
   Text("وضع اللغة")
   Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
    listOf("تلقائي متعدد اللغات","لغة مفضلة","لغة واحدة").forEachIndexed { i,label ->
     FilterChip(policy==i,onClick={
      when(i) {
       0 -> set { it.copy(language="multi",languages=emptyList()) }
       1 -> set { it.copy(language="multi",languages=listOf(it.languages.firstOrNull() ?: "en")) }
       else -> {
        if(Models.isParakeet(s.selectedModel)) {
         val whisper=Models.multilingualWhisper(o)
         if(whisper==null) { Toast.makeText(context,"قفل لغة واحدة يحتاج Whisper مثبتاً",Toast.LENGTH_SHORT).show();return@FilterChip }
         Models.select(whisper)
        }
        set { it.copy(language=it.languages.firstOrNull() ?: "en",languages=emptyList()) }
       }
      }
     },enabled=enabled,label={Text(label)})
    }
   }
   if(policy!=0) SettingRow(if(fixed) "لغة التفريغ" else "اللغة المفضلة",languageName(if(fixed) o.language else o.languages.first())) {
    TextButton(enabled=enabled,onClick={pickLanguage=true}) { Text("اختيار") }
   }
   Hint(if(Models.isParakeet(s.selectedModel)) "Ultra يدعم 25 لغة أوروبية. تصنيف النص تقديري ويترك الكلام القصير دون لغة. لا يوفر مفكّكه قفل لغة. استخدم Whisper للقفل الصوتي." else "تُكتشف اللغة لكل نافذة. اللغة المفضلة ترجّح نتيجة متقاربة وتبقى اللغات الأخرى متاحة.")
   if(ModernCatalog.get(s.selectedModel)==null) Toggle("ترجمة إلى الإنجليزية","يكتب الترجمة الإنجليزية بدل النص الأصلي. نماذج Turbo ضعيفة في الترجمة؛ استخدم Small أو Medium أو Large v3.",o.translate,enabled) { v -> set { it.copy(translate=v) } }
   OutlinedTextField(value=o.prompt,onValueChange={ v -> set { it.copy(prompt=v.take(300)) } },enabled=enabled,
    label={Text("أسماء ومصطلحات (اختياري)")},placeholder={Text("مثال: WhisperStudio، Samsung، سمو الأمير…")},
    supportingText={Text("يساعد النموذج يكتب الأسماء والمصطلحات صح. اكتب كلمات قليلة مفصولة بفواصل.")},
    modifier=Modifier.fillMaxWidth(),maxLines=3)
   if(Models.isEnglishOnly(s.selectedModel) && o.language !in setOf("auto","multi","en")) Text("النموذج الحالي إنجليزي فقط.",color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
  }
  Section("الجودة والسرعة") {
   Text("الوضع",style=MaterialTheme.typography.bodyMedium)
   Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
    (0..2).forEach { q -> FilterChip(selected=o.quality==q,onClick={set { it.copy(quality=q,gapFill=q>0,secondPass=q>0,deepRecovery=it.deepRecovery && q>0) }},enabled=enabled,label={Text(qualityName(q))}) }
   }
   if(NpuEncoder.supported && WhisperChip.fits(s.selectedModel)) TurboChipCard(s)
   val npuTools by Models.tools.collectAsStateWithLifecycle()
   if(NpuEncoder.supported) Toggle("شريحة NPU مع Ultra",if(ModernCatalog.NPU in npuTools) "Ultra يقرأ على شريحة الذكاء بدل المعالج: أسرع وأبرد. إذا وقفت الشريحة يكمّل المعالج من نفس المكان."
     else "يحتاج تنزيل «تسريع Ultra · شريحة NPU» من تبويب النماذج.",o.npu && ModernCatalog.NPU in npuTools,enabled && ModernCatalog.NPU in npuTools) { v -> set { it.copy(npu=v) } }
   if(Models.isParakeet(s.selectedModel)) {
    Card(modifier=Modifier.fillMaxWidth()) {
     Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
      Toggle("استعادة الكلمات القصيرة","يفحص فجوات أقصر ويعيد سماعها بسياق أوسع. قد يزيد وقت التفريغ واستهلاك البطارية.",o.deepRecovery,enabled) { v ->
       set { if(v) it.copy(deepRecovery=true,quality=2,vad=true,gapFill=true,secondPass=true,recoverySeconds=maxOf(20,it.recoverySeconds))
             else it.copy(deepRecovery=false) }
      }
      if(o.deepRecovery) {
       Hint("راجع الاقتراحات في تبويب مشاهدة. إيقاف الاستعادة يُبقي إعدادات الدقة الحالية.")
       if(!o.vad || !o.gapFill || o.recoverySeconds==0 || !o.secondPass) Hint("أعد تشغيل خيار الاستعادة لتفعيل إعدادات الفحص المطلوبة.")
       else if(!o.smart || Models.smartModel(o,s.selectedModel)==null) Hint("للمراجعة بنموذج ثانٍ، ثبّت نموذجاً إضافياً وفعّل التفريغ الذكي.")
       else if(o.readsTrack(s.selectedModel)) Hint("مراجعة محدودة للفجوات والأسطر المشكوك فيها فقط.")
       else Hint("النموذج الثاني يراجع الأسطر المؤهلة دون حد زمني. يمكنك إيقاف العملية.")
      }
     }
    }
   }
   var advancedRecovery by rememberSaveable { mutableStateOf(false) }
   TextButton(onClick={advancedRecovery=!advancedRecovery}) { Text("خيارات الاستعادة المتقدمة") }
   if(advancedRecovery) {
    Text("أقل وقت إضافي (يزيد مع طول الملف إلى خُمس وقت التفريغ)")
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
     listOf(0,5,20,60,120).forEach { budget ->
      FilterChip(o.recoverySeconds==budget,onClick={set { it.copy(recoverySeconds=budget) }},enabled=enabled,label={Text("$budget ث")})
     }
    }
    Toggle("السماح بنموذج احتياطي مثبت","يراجع الفجوات والأسطر المشكوك فيها محلياً حسب الميزانية.",o.smart,enabled && o.quality>0) { v -> set { it.copy(smart=v) } }
   }
   Hint(if(Models.isParakeet(s.selectedModel)) when(o.quality) {
    0 -> "قراءة أساسية واحدة على المعالج."
    1 -> "قراءة أساسية واستعادة انتقائية ضمن الميزانية. راجع الكلمات المقترحة في مشاهدة."
    else -> "يقارن الصوت الخام والمعزّز وقد يجرّب قنوات الستيريو منفصلة داخل الفجوات."
   } else when(o.quality) {
    0 -> "قراءة واحدة لكل مقطع ونافذة مُرمّز أقصر للمقاطع القصيرة. الأسرع، وقد يخطئ في الكلام غير الواضح."
    1 -> "قراءة واحدة، ويعيد فك المقطع فقط إذا بدا خاطئاً أو مكرراً. أفضل توازن، وهو المقترح."
    else -> "بحث شعاعي (Beam 5) بين عدة احتمالات."
   })
   Text("عدد الأنوية · تلقائي يتكيّف مع الخلفية (الآن ${Cpu.performanceCores})",style=MaterialTheme.typography.bodyMedium)
   Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
    listOf(0,3,4,5,6,8).forEach { n -> FilterChip(selected=o.threads==n,onClick={set { it.copy(threads=n) }},enabled=enabled,label={Text(if(n==0) "تلقائي" else "$n")}) }
   }
   Hint("الأنوية الكبيرة فقط أسرع عادة؛ الأنوية الموفّرة للطاقة تبطئ الباقي.")
   Toggle("تفريغ ذكي",smartHint(s),o.smart,enabled) { v -> set { it.copy(smart=v) } }
   if(o.smart) {
    var pickSmart by remember { mutableStateOf(false) }
    SettingRow("نموذج التفريغ الذكي", if(o.smartModel.isBlank() || o.smartModel !in files) "تلقائي · " + (Models.smartModel(o,s.selectedModel)?.let(Models::label) ?: "ما فيه نموذج ثانٍ") else Models.label(o.smartModel)) {
     Box {
      TextButton(enabled=enabled,onClick={ pickSmart=true }) { Text("تغيير") }
      DropdownMenu(expanded=pickSmart,onDismissRequest={pickSmart=false}) {
       DropdownMenuItem(text={Text(if(s.options.readsTrack(s.selectedModel)) "تلقائي · دون Large" else "تلقائي · Cohere ثم أفضل Turbo")},onClick={ set { it.copy(smartModel="") }; pickSmart=false })
       files.forEach { f -> DropdownMenuItem(text={Text(Models.label(f))},onClick={ set { it.copy(smartModel=f) }; pickSmart=false }) }
      }
     }
    }
   }
  }
  Section("الصمت والتوقيت") {
   Toggle("تخطّي الصمت · Silero","يكشف الكلام في الملف كله ثم يقطّع على السكتات الحقيقية، فيسرّع ويمنع قطع الكلمات. إذا أطفأته يفرّغ كل شيء، والتوقيت يُضبط على ارتفاع الصوت.",o.vad,enabled) { v -> set { it.copy(vad=v) } }
   if(o.vad) {
    Text("الحساسية: ${listOf("منخفضة","متوسطة","عالية · للهمس","عالية جداً · لا يفوّت الخافت")[o.sensitivity.coerceIn(0,3)]}",style=MaterialTheme.typography.bodyMedium)
    Slider(value=o.sensitivity.toFloat(),onValueChange={v->set { it.copy(sensitivity=Math.round(v).coerceIn(0,3)) }},steps=2,valueRange=0f..3f,enabled=enabled)
    Hint(when(o.sensitivity) {
     3 -> "يقبل أي صوت قد يكون كلاماً، والمرور الثاني يرجع لكل مكان صوته أعلى من الخلفية ولم يُكتب له شيء. أبطأ قليلاً، وقد يكتب كلاماً من ضجيج قريب من الصوت."
     2 -> "للهمس والصوت الواطي. المرور الثاني يرجع أيضاً لما صوته أعلى بوضوح من الخلفية."
     else -> "إذا ضاع كلام خافت ارفعها إلى «عالية» أو «عالية جداً»."
    })
    Toggle("لا تتخطَّ أي جزء","يوسّع الفحص بين الجمل، وقد يستبعد الفجوات الهادئة جداً. مع Ultra استخدم «قراءة المسار كاملًا» في شاشة التفريغ لتغطية كل الوقت.",o.keepAll,enabled) { v -> set { it.copy(keepAll=v) } }
   }
   Toggle("ضبط التوقيت على الكلام","يقصّ بداية ونهاية كل مقطع على حدود الكلام المكتشف، أو على ارتفاع الصوت حيث لم يُكتشف كلام، فلا تظهر الترجمة قبل الكلام أو تبقى بعده.",o.snap,enabled) { v -> set { it.copy(snap=v) } }
   Text("أقصى طول للسطر",style=MaterialTheme.typography.bodyMedium)
   Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
    listOf(0 to "بلا حد",32 to "32",42 to "42",60 to "60").forEach { (n,label) -> FilterChip(selected=o.maxChars==n,onClick={set { it.copy(maxChars=n) }},enabled=enabled,label={Text(label)}) }
   }
   Hint("أسطر أقصر = توقيت أدق لكل جملة. 42 حرفاً معيار الترجمة الشائع.")
   Text("أسطر كل مقطع",style=MaterialTheme.typography.bodyMedium)
   Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
    FilterChip(selected=o.lines==2,onClick={set { it.copy(lines=2) }},enabled=enabled,label={Text("سطران · الجمل متصلة")})
    FilterChip(selected=o.lines==1,onClick={set { it.copy(lines=1) }},enabled=enabled,label={Text("سطر واحد")})
   }
   Hint("سطران: الجملة المتصلة تبقى في مقطع واحد حتى سطرين، ولا تُقسم إلا عند نهاية جملة أو فاصلة أو توقف.")
   Toggle("تقسيم السطرين بقواعد Netflix","السطر الأطول تحت، وما يبقى فوق كلمة أو كلمتين لحالهم، والقسمة بعد علامات الترقيم أو قبل and/but/of/to…، وما تفصل the عن الاسم ولا I عن الفعل ولا الاسم الأول عن الأخير (القواعد اللغوية للإنجليزي). يتغير مكان كسر السطر فقط، مو الكلمات ولا التوقيت. يطبَّق على التفريغات الجديدة.",
    o.netflixLines,enabled && o.lines==2) { v -> set { it.copy(netflixLines=v) } }
   if(o.netflixLines && o.lines==2 && o.maxChars>0 && s.cues.isNotEmpty()) OutlinedButton(enabled=enabled,onClick={
    val n=Sessions.rebreakLines(o.maxChars)
    Toast.makeText(context,if(n>0) "تغيّر مكان الكسر في $n مقطع · ↶ للتراجع" else "كل الأسطر مقسومة صح",Toast.LENGTH_SHORT).show() },modifier=Modifier.fillMaxWidth()) { Text("طبّقها على التفريغ الحالي") }
   Toggle("مرور ثانٍ للأصوات الفائتة","بعد التفريغ يعود للأماكن التي فيها صوت يشبه الكلام ولم يُكتب لها شيء، ويعيد تفريغها بعد رفع الصوت. يضيف وقتاً قليلاً.",o.secondPass,enabled && o.vad) { v -> set { it.copy(secondPass=v) } }
  }
  Section("المتحدثون") {
   val tools by Models.tools.collectAsStateWithLifecycle()
   Toggle("قراءة الأصوات المتداخلة",if(ModernCatalog.OVERLAP in tools) "إذا تكلم شخصان بنفس الوقت، يقرأ كل واحد لحاله ويكتبهم سطرين بشرطة. يشتغل بعد التفريغ بنموذج Ultra. تقدر تشغّله لاحقاً من «حفظ ومشاركة»."
     else "يحتاج تنزيل «الأصوات المتداخلة · Ultra» من تبويب النماذج، ثم يشتغل بعد كل تفريغ.",o.overlap && ModernCatalog.OVERLAP in tools,enabled && ModernCatalog.OVERLAP in tools) { v -> set { it.copy(overlap=v) } }
   Toggle("تمييز المتحدثين بعد كل تفريغ","يعرف من تكلم ومتى على جهازك (pyannote + CAM++). يضيف دقيقة تقريباً لكل 10 دقائق. تقدر تشغّله لاحقاً من «حفظ ومشاركة».",o.speakersAuto,enabled) { v -> set { it.copy(speakersAuto=v) } }
   Text("عدد المتحدثين",style=MaterialTheme.typography.bodyMedium)
   Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
    listOf(0,2,3,4,5,6).forEach { n -> FilterChip(selected=o.speakerCount==n,enabled=enabled,onClick={ set { it.copy(speakerCount=n) } },label={Text(if(n==0) "تلقائي" else "$n")}) }
   }
   Hint("إذا كنت تعرف العدد حدّده: النتيجة أدق، خصوصاً مع أصوات متشابهة.")
   Text("التفريق بين الأصوات المتشابهة",style=MaterialTheme.typography.bodyMedium)
   Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
    listOf(0 to "أقل",1 to "متوازن",2 to "أدق").forEach { (v,label) -> FilterChip(selected=o.speakerSplit==v,enabled=enabled,onClick={ set { it.copy(speakerSplit=v) } },label={Text(label)}) }
   }
   Hint("«أدق» يفصل الأصوات المتقاربة لكنه قد يقسم الشخص نفسه إلى صوتين (تقدر تدمجهما). «أقل» عكسه.")
   Text("الظهور في الترجمة",style=MaterialTheme.typography.bodyMedium)
   Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
    listOf(Speakers.STYLE_NONE to "بدون",Speakers.STYLE_DASHES to "شرطة الحوار",Speakers.STYLE_NAMES to "الأسماء").forEach { (v,label) ->
     FilterChip(selected=o.speakerStyle==v,onClick={ set { it.copy(speakerStyle=v) } },label={Text(label)}) }
   }
   Hint("شرطة الحوار: المقطع الذي يرد فيه شخص على آخر يُكتب سطرين يبدأ كل منهما بشرطة. الأسماء: «أحمد: …» عند تغيّر المتحدث.")
   Toggle("لون لكل متحدث في الحرق","المعاينة والحرق وملف ASS بلون لكل صوت.",o.speakerColors,true) { v -> set { it.copy(speakerColors=v) } }
  }
  Section("التصحيح التلقائي") {
   Toggle("حذف أصوات التردد","يحذف «آآ»، «اممم»، «uh»، «um» وما شابه من الترجمة الجديدة.",o.fillers,enabled) { v -> set { it.copy(fillers=v) } }
   Text("شكل الأرقام",style=MaterialTheme.typography.bodyMedium)
   Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
    listOf(0 to "كما هي",1 to "123",2 to "١٢٣").forEach { (d,label) -> FilterChip(selected=o.digits==d,enabled=enabled,onClick={ set { it.copy(digits=d) } },label={Text(label)}) }
   }
   Text("قواعد الاستبدال",style=MaterialTheme.typography.bodyMedium)
   o.rules.forEachIndexed { i, (from,to) ->
    Row(verticalAlignment=Alignment.CenterVertically) {
     Text("$from ← $to",modifier=Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
     TextButton(enabled=enabled,onClick={ set { it.copy(rules=it.rules.filterIndexed { k,_ -> k!=i }) } }) { Text("حذف") }
    }
   }
   var from by rememberSaveable { mutableStateOf("") }; var to by rememberSaveable { mutableStateOf("") }
   Row(horizontalArrangement=Arrangement.spacedBy(6.dp),verticalAlignment=Alignment.CenterVertically) {
    OutlinedTextField(value=from,onValueChange={from=it},singleLine=true,modifier=Modifier.weight(1f),placeholder={Text("واتس اب")})
    Text("←")
    OutlinedTextField(value=to,onValueChange={to=it},singleLine=true,modifier=Modifier.weight(1f),placeholder={Text("واتساب")})
    TextButton(enabled=enabled && from.isNotBlank(),onClick={ set { it.copy(rules=it.rules+(from.trim() to to.trim())) }; from=""; to="" }) { Text("إضافة") }
   }
   Hint("تُطبَّق على كل تفريغ جديد. لتطبيقها على الترجمة الحالية:")
   OutlinedButton(enabled=enabled && Cleanup.active(o) && s.cues.isNotEmpty(),onClick={ val n=Sessions.cleanup(); android.widget.Toast.makeText(context,"عُدّل $n مقطع · ↶ للتراجع",android.widget.Toast.LENGTH_SHORT).show() }) { Text("تطبيق على المقاطع الحالية") }
  }
  Section("العمل في الخلفية") {
   val exempt = rememberBatteryExempt()
   SettingRow("استثناء من تحسين البطارية", if(exempt) "مفعّل · التفريغ والتنزيل يكملان والشاشة مطفأة" else "غير مفعّل · قد يوقف أندرويد التطبيق في الخلفية") {
    if(!exempt) TextButton(onClick={ Power.request(context) }) { Text("السماح") }
   }
   Hint("في سامسونج أيضاً: الإعدادات ← العناية بالجهاز ← البطارية ← حدود استخدام الخلفية، وتأكد أن WhisperStudio ليس ضمن التطبيقات النائمة.")
   Toggle("وضع الأداء تلقائياً","مطفي من الأساس: «وضع الأداء» يشتغل لما تضغط زره وقت التفريغ أو الحرق. إذا شغّلت هذا الخيار: لو تُرك الجوال 30 ثانية أثناء الشغل تتحول الشاشة إلى سوداء خافتة بدل أن تنطفئ، فيبقى التطبيق على كل الأنوية. للخروج اسحب للأعلى أو اضغط 3 مرات.",o.autoPerformance,true) { v -> set { it.copy(autoPerformance=v) } }
   Toggle("إطفاء الشاشة بعد الانتهاء","إذا خلص التفريغ (أو القائمة كلها) والجوال على وضع الأداء، تبقى الشاشة سوداء وتنطفئ حسب مهلة القفل في جوالك، بدل ما ترجع للتطبيق مضاءة. مناسب لقائمة تشتغل طول الليل.",o.sleepAfter,true) { v -> set { it.copy(sleepAfter=v) } }
   Hint("للأفضل: العناية بالجهاز ← الأداء ← «قياسي» لا «خفيف»، وضع الجوال على سطح بارد بلا غطاء أثناء الملفات الطويلة.")
  }
  Section("الخصوصية") {
   Hint("كل التفريغ يتم على جهازك. الإنترنت يُستخدم فقط لتنزيل النماذج.")
  }
  // The installed version, so an update that did not install is easy to tell.
  val version = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).let { "${it.versionName} (${it.longVersionCode})" } }.getOrDefault("؟") }
  Text("WhisperStudio $version", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
   modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp), textAlign = TextAlign.Center)
 }
 if(pickLanguage) AlertDialog(onDismissRequest={pickLanguage=false},title={Text("لغة الكلام")},text={
  LazyColumn(Modifier.heightIn(max=420.dp)) {
   items(languages.drop(2),key={it.first}) { (code,label) ->
    Row(Modifier.fillMaxWidth().clickable { set { if(it.language in setOf("multi","auto")) it.copy(languages=listOf(code)) else it.copy(language=code) }; pickLanguage=false }.padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
     RadioButton(selected=code==o.language || code in o.languages,onClick=null)
     Text(label,Modifier.padding(start=10.dp).weight(1f))
     Text(code,style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
   }
  }
 },confirmButton={TextButton(onClick={pickLanguage=false}){Text("إغلاق")}})
}

/** A settings group that folds away when not needed, so the screen opens short; tap the title
 * to open it. [startOpen] keeps the first, most-used group visible by default. */
@Composable private fun Section(title: String, startOpen: Boolean = false, content: @Composable ColumnScope.()->Unit) {
 var open by rememberSaveable(title) { mutableStateOf(startOpen) }
 Card(Modifier.fillMaxWidth()) {
  Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
   Row(Modifier.fillMaxWidth().clickable { open=!open },verticalAlignment=Alignment.CenterVertically) {
    Text(title,style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.primary,modifier=Modifier.weight(1f))
    Text(if(open) "▴" else "▾",color=MaterialTheme.colorScheme.primary)
   }
   if(open) content()
  }
 }
}
@Composable private fun SettingRow(label: String, value: String, action: @Composable ()->Unit) {
 Row(verticalAlignment=Alignment.CenterVertically) {
  Column(Modifier.weight(1f)) { Text(label,style=MaterialTheme.typography.bodyMedium); Text(value,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis) }
  action()
 }
}
/** One line that opens to the full explanation (tap again to fold it). */
@Composable private fun Explain(title: String, text: String) {
 var open by rememberSaveable(title) { mutableStateOf(false) }
 Text(if(open) text else title,style=MaterialTheme.typography.bodySmall,color=if(open) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
  modifier=Modifier.fillMaxWidth().clickable { open=!open }.padding(vertical=4.dp))
}
/** A long note beside a choice: two lines, the rest on a tap. */
@Composable private fun Folded(text: String, modifier: Modifier = Modifier) {
 var open by remember(text) { mutableStateOf(false) }
 Text(text,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=if(open) Int.MAX_VALUE else 2,overflow=TextOverflow.Ellipsis,
  modifier=modifier.clickable { open=!open })
}
@Composable private fun Hint(text: String) = Text(text,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
@Composable private fun Toggle(label: String, hint: String, value: Boolean, enabled: Boolean, onChange: (Boolean)->Unit) {
 Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
  Column(Modifier.weight(1f).padding(end=8.dp)) { Text(label,style=MaterialTheme.typography.bodyMedium); Text(hint,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant) }
  Switch(checked=value,onCheckedChange=onChange,enabled=enabled)
 }
}

@Composable private fun Guide() {
 Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
  Text("طريقة الاستخدام",style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.primary)
  Step("1","النماذج","نزّل نموذجاً واضغط «استخدام». Small Q8 للسرعة، وLarge v3 Turbo للدقة في العربي والروسي.")
  Step("2","الإعدادات","اختر لغة الكلام (أو تلقائي) والوضع. «متوازن» هو الأنسب غالباً.")
  Step("3","تفريغ","اختر ملف فيديو أو صوت ثم «ابدأ التفريغ». تقدر تقفل الشاشة، والتفريغ يكمل في الخلفية.")
  Step("4","مشاهدة","اضغط أي مقطع لتشوفه مع الفيديو، و«تعديل» لتصحيح النص أو الوقت.")
  Step("5","حفظ","«حفظ ومشاركة» يصدّر SRT أو VTT أو نصاً إلى التنزيلات/WhisperStudioLab.")
  Step("6","حرق","تبويب «حرق»: اختر الفيديو واستورد الترجمة (أو استخدم التفريغ الحالي)، اسحب الترجمة لمكانها واختر الشكل، ثم «حرق» أو «دمج فوري».")
  Text("نصائح",style=MaterialTheme.typography.titleSmall)
  Hint("• الجمل الطويلة تتقسم تلقائياً حسب «أقصى طول للسطر» في الإعدادات. للتفريغ القديم اضغط «تقسيم الجمل الطويلة».")
  Hint("• الأسرع: Small Q8 + وضع سريع. الأدق: Large v3 Turbo + وضع دقيق. Medium أبطأ من Turbo وأقل دقة.")
  Hint("• أضف الأسماء والمصطلحات المتكررة في الإعدادات ليكتبها النموذج صح.")
  Hint("• الكلمات المسطّرة بالبرتقالي شكّ فيها النموذج؛ زر «مراجعة» يعرض مقاطعها فقط.")
  Hint("• للفيديو بأكثر من لغة: اللغة «متعدد اللغات» وحدّد اللغات الموجودة.")
  Hint("• «حفظ ومشاركة» يصدّر SRT أو VTT أو ASS أو نصاً أو PDF، أو يشارك الملف مباشرة.")
  Hint("• مقطع غير مضبوط؟ «تعديل» ← «إعادة تفريغه بنموذج أكبر»؛ تظهر النتيجة اقتراحاً تقبله أو ترفضه.")
  Hint("• كل ملف مشروع مستقل: زر «المشاريع» يفتح أي تفريغ سابق.")
  Hint("• شارك فيديو من المعرض إلى WhisperStudio ليُفتح مباشرة، أو عدة فيديوهات لتدخل «قائمة الانتظار».")
  Hint("• «دمج فوري» يضيف الترجمة كمسار في ثوانٍ؛ «الحرق» يرسمها داخل الصورة.")
  Hint("• «حفظ ومشاركة» ← «تمييز المتحدثين» يعرف من تكلم ومتى: مقطع فيه صوتان يُعرض بشرطة حوار لكل صوت، أو بأسماء المتحدثين، أو بلون لكل متحدث في الحرق.")
  Hint("• لموسيقى أو ريح أو زحمة: الضوضاء «ذكاء اصطناعي» ينقّي الكلام قبل التفريغ.")
  Hint("• في «مشاهدة»: الخط الزمني يعرض موجة الصوت والمقاطع. اسحب طرف أي مقطع لضبط توقيته، أو أوقف الفيديو واضغط «البداية هنا» أو «النهاية هنا» أو «تقسيم هنا».")
  Hint("• «إبراز الكلمة المنطوقة» في الحرق يلوّن كل كلمة لحظة نطقها.")
  Hint("• ↶ و↷ للتراجع والإعادة، و«ضبط توقيت الترجمة كلها» لتقديمها أو تأخيرها.")
  Hint("• إذا ضاع كلام هادئ أو همس: فعّل «تقوية الهمس». وللضوضاء الثابتة اختر الضوضاء «عادي». الاثنين يشتغلون مع بعض.")
  Hint("• سمعت كلام ما انكتب وأنت تشاهد؟ اضغط «📍 بداية جزء» تحت الفيديو، ولما يخلص الكلام «🏁 نهاية الجزء»، ثم «فرّغ الجزء» بنموذج أكبر؛ تطلع النتيجة اقتراحاً.")
  Hint("• Silero يفوّت كلام خافت؟ ارفع الحساسية إلى «عالية جداً»، أو فعّل «لا تتخطَّ أي جزء» في الإعدادات؛ الاثنين يحافظون على التوقيت.")
  Hint("• «تفريغ ذكي»: Ultra يفرّغ الملف كله، ثم نموذج ثانٍ (Cohere هو الأنسب) يعيد السطور المشكوك فيها والأماكن اللي ما انكتب فيها شي، وتطلع اقتراحات. الكلمة الناقصة تنكتب لحالها فقط إذا سمعها النموذجان.")
  Hint("• الكلام الواطي تحت موسيقى الفيلم: Ultra يرجع له الآن لحاله في مرور أخير، بدون أي إعداد.")
  Hint("• جزء ضاع منه كلام ومو عارف السبب؟ حدده تحت الفيديو في «مشاهدة» ثم «تشخيص»: تقرير أرقام بس يقول ليش ضاع وإيش يحله، وتقدر تنسخه.")
  Hint("• تبويب «النماذج» ← «اختبار السرعة» يقيس كل نموذج عندك على 30 ثانية من ملفك.")
  Hint("• للإنجليزي جرّب Parakeet من تبويب النماذج: أسرع بكثير من Turbo، وتوقيت كل كلمة من النموذج نفسه.")
  Hint("• Parakeet فوّت كلمات بلغة ثانية أو صوت واطي؟ فعّل «سد الثغرات»: بعد التفريغ يعيد قراءة الكلام اللي ما انكتب له شي، وتطلع الكلمات اقتراحات في «مشاهدة». التفريغ نفسه ما يتغير.")
  Hint("• «لا تتخطَّ أي جزء» بس إذا لاحظت إن Silero تخطى كلام: في اختبارات المحرك ما حسّن الدقة، وخلّى بداية المقاطع أقل دقة.")
  Hint("• فيديو فيه همس أو صوت واطي أو ضجيج: فعّل «تقوية الهمس» لحالها، وخلّ الباقي على الأساس. للفيديو الواضح خلّها مطفية.")
  Hint("• إذا أوقف أندرويد التفريغ، يستأنف التطبيق تلقائياً من آخر مقطع.")
  Hint("• اضغط «السماح» في بطاقة البطارية مرة واحدة؛ بعدها يكمل التفريغ والتنزيل والشاشة مطفأة.")
  Hint("• لأقصى سرعة أثناء التفريغ أو الحرق: «وضع الأداء» ثم اقلب الجوال على وجهه.")
  Hint("• إذا انقطع التنزيل أو التفريغ، يظهر زر «متابعة» ويكمل من حيث توقف.")
 }
}
@Composable private fun Step(number: String, title: String, body: String) {
 Row(verticalAlignment=Alignment.Top) {
  Surface(shape=RoundedCornerShape(50),color=MaterialTheme.colorScheme.primaryContainer,modifier=Modifier.size(26.dp)) {
   Box(contentAlignment=Alignment.Center) { Text(number,style=MaterialTheme.typography.labelLarge) }
  }
  Column(Modifier.padding(start=10.dp)) { Text(title,style=MaterialTheme.typography.titleSmall); Text(body,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant) }
 }
}

// ───────────────────────── Background reliability ─────────────────────────

private object Power {
 // Assumed exempt when the system cannot tell (no power service, as when screens are drawn
 // off-device for the screenshots), so no banner shows by mistake.
 fun exempt(context: Context) = runCatching { context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(true)
 /** Samsung and other OEMs stop "optimized" apps in the background even with a foreground service. */
 @android.annotation.SuppressLint("BatteryLife")
 fun request(context: Context) {
  runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))) }
   .onFailure { runCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
 }
}
@Composable private fun rememberBatteryExempt(): Boolean {
 val context = LocalContext.current
 val owner = LocalLifecycleOwner.current
 var exempt by remember { mutableStateOf(Power.exempt(context)) }
 DisposableEffect(owner) {
  val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) exempt = Power.exempt(context) }
  owner.lifecycle.addObserver(observer)
  onDispose { owner.lifecycle.removeObserver(observer) }
 }
 return exempt
}
@Composable private fun BatteryBanner() {
 val context = LocalContext.current
 if (rememberBatteryExempt()) return
 Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
  Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
   Text("ليكمل التفريغ والتنزيل والشاشة مطفأة، اسمح للتطبيق بالعمل بلا قيود البطارية.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
   TextButton(onClick = { Power.request(context) }) { Text("السماح") }
  }
 }
}

// ───────────────────────── Performance screen ─────────────────────────

/** Android gives the app every CPU core (and the highest clocks) only while it
 * is on screen; with the screen off a foreground service is moved to a smaller
 * core set. This keeps the app on screen at minimum brightness with a black
 * OLED image (almost no battery) until the job ends or the screen is touched. */
@Composable private fun PerformanceScreen(s: StudioState, burn: BurnState, done: Boolean, sleep: Boolean, onExit: () -> Unit) {
 val activity = androidx.activity.compose.LocalActivity.current
 // All done: stop holding the screen on, so it turns off after the phone's own timeout
 // (after a moment: the next file of a queue starts within it).
 LaunchedEffect(done, sleep, activity) {
  val window = activity?.window ?: return@LaunchedEffect
  if (done && sleep) { delay(2500); window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
  else window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
 }
 DisposableEffect(activity) {
  val window = activity?.window
  val previous = window?.attributes?.screenBrightness
  window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
  window?.attributes = window?.attributes?.apply { screenBrightness = 0.01f }
  val bars = window?.let { androidx.core.view.WindowCompat.getInsetsController(it, it.decorView) }
  bars?.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
  bars?.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
  onDispose {
   window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
   window?.attributes = window?.attributes?.apply { screenBrightness = previous ?: -1f }
   bars?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
  }
 }
 // Slowly move the text so no pixel stays lit in one place.
 var shift by remember { mutableIntStateOf(0) }
 LaunchedEffect(Unit) { while (true) { delay(20_000); shift = (shift + 1) % 8 } }
 val progress = if (s.running || !burn.running) s.progress else burn.progress
 val status = when { s.running -> s.status; burn.running -> burn.message; else -> listOf(s.status, burn.message).firstOrNull { it.isNotBlank() }.orEmpty() }
 // Locked like Galaxy's game mode: a long swipe up or three quick taps leave it,
 // so a touch in the pocket or a brushed hand does not.
 var pulled by remember { mutableFloatStateOf(0f) }
 var taps by remember { mutableStateOf(emptyList<Long>()) }
 val exit by rememberUpdatedState(onExit)
 Box(Modifier.fillMaxSize().background(Color.Black)
  .pointerInput(Unit) {
   detectTapGestures {
    val now = SystemClock.uptimeMillis()
    taps = (taps + now).filter { now - it < 1200 }
    if (taps.size >= 3) { taps = emptyList(); exit() }
   }
  }
  .pointerInput(Unit) {
   detectVerticalDragGestures(onDragStart = { pulled = 0f }, onDragEnd = {
    if (-pulled > size.height * 0.3f) exit()
    pulled = 0f
   }, onDragCancel = { pulled = 0f }) { change, dy -> change.consume(); pulled += dy }
  }) {
  Column(Modifier.align(Alignment.Center).offset(x = ((shift % 4) * 14 - 21).dp, y = ((shift / 4) * 40 - 20).dp),
   horizontalAlignment = Alignment.CenterHorizontally) {
   Text(if (done) "✓ اكتمل" else "$progress%", color = Color(0xFF3A3F4A), style = MaterialTheme.typography.displaySmall)
   Text(status, color = Color(0xFF30343C), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 32.dp))
   // The hint brightens as the swipe or the taps get closer to unlocking.
   val near = maxOf((-pulled / 600f).coerceIn(0f, 1f), taps.size / 3f)
   if (done && sleep) Text("تنطفئ الشاشة حسب مهلة القفل في جوالك", color = Color(0xFF30343C), style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 8.dp))
   Text("🔒 اسحب للأعلى أو اضغط 3 مرات للخروج", color = androidx.compose.ui.graphics.lerp(Color(0xFF24272E), Color(0xFF8A93A6), near),
    style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 12.dp))
  }
 }
}
