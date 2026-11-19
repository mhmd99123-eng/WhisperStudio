package com.whisperstudio

import android.Manifest
import android.content.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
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
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class MainActivity: ComponentActivity() {
 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState)
  setContent {
   MaterialTheme(colorScheme=darkColorScheme(primary=Color(0xFF9EBBFF),secondary=Color(0xFF83D4BC),background=Color(0xFF10131C),surface=Color(0xFF181D29),surfaceVariant=Color(0xFF222838))) {
    // The interface is Arabic; keep it right-to-left even on an English system locale.
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { Studio() }
   }
  }
 }
}

private enum class Tab(val label: String) { Transcribe("تفريغ"), Watch("مشاهدة"), Models("النماذج"), Settings("الإعدادات") }

/** Whisper language codes, with the languages most likely to be used first. */
private val languages = listOf(
 "auto" to "تلقائي", "ar" to "العربية", "en" to "English", "ru" to "Русский", "fr" to "Français", "es" to "Español",
 "de" to "Deutsch", "tr" to "Türkçe", "fa" to "فارسی", "ur" to "اردو", "hi" to "हिन्दी", "bn" to "বাংলা", "id" to "Indonesia",
 "ms" to "Melayu", "zh" to "中文", "ja" to "日本語", "ko" to "한국어", "it" to "Italiano", "pt" to "Português", "nl" to "Nederlands",
 "pl" to "Polski", "uk" to "Українська", "he" to "עברית", "sv" to "Svenska", "el" to "Ελληνικά", "ta" to "தமிழ்", "sw" to "Kiswahili",
 "so" to "Soomaali", "tl" to "Tagalog", "vi" to "Tiếng Việt", "th" to "ไทย", "az" to "Azərbaycan", "kk" to "Қазақ", "uz" to "Oʻzbek"
)
private fun languageName(code: String) = languages.firstOrNull { it.first == code }?.second ?: code
/** Audio preparation presets: label and what it does. */
private val enhancements = listOf(
 "بدون" to "الصوت كما هو.",
 "خفيف" to "يزيل الطنين ويضبط مستوى الصوت. مناسب لأغلب الملفات.",
 "همس" to "يرفع الأصوات الواطية بقوة ويرفع حساسية كشف الكلام. للهمس والكلام البعيد.",
 "ضوضاء" to "يزيل الضوضاء الثابتة (مكيف، مروحة، زحمة) بعد أخذ بصمتها من فترات الصمت."
)
private fun qualityName(q: Int) = when(q) { 0 -> "سريع"; 1 -> "متوازن"; else -> "دقيق" }

/** Bidi-isolated so "start → end" never flips inside Arabic text. */
private val isolateLtr = Char(0x2066)
private val popIsolate = Char(0x2069)
private fun range(a: Long, b: Long) = "$isolateLtr${Srt.time(a)} → ${Srt.time(b)}$popIsolate"

@Composable private fun Studio() {
 val s by Sessions.state.collectAsStateWithLifecycle()
 var tab by rememberSaveable { mutableStateOf(Tab.Transcribe) }
 var help by rememberSaveable { mutableStateOf(false) }
 Scaffold(
  modifier=Modifier.fillMaxSize(),
  topBar={
   Surface { Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal=16.dp,vertical=12.dp),verticalAlignment=Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
     Text("WhisperStudio",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
     Text(tab.label,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.secondary)
    }
    if(s.running) Text("${s.progress}%",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary)
    TextButton(onClick={help=true}) { Text("التعليمات") }
   } }
  },
  bottomBar={
   NavigationBar {
    Tab.entries.forEach { t ->
     NavigationBarItem(selected=tab==t,onClick={tab=t},label={Text(t.label)},icon={
      Icon(when(t) { Tab.Transcribe->Icons.Default.Edit; Tab.Watch->Icons.Default.PlayArrow; Tab.Models->Icons.Default.List; Tab.Settings->Icons.Default.Settings },contentDescription=null)
     })
    }
   }
  }
 ) { insets ->
  val modifier=Modifier.padding(insets).fillMaxSize()
  when(tab) {
   Tab.Transcribe -> TranscribeScreen(s,modifier,onSettings={tab=Tab.Settings},onModels={tab=Tab.Models},onPlayCue={ ms -> Playback.pendingSeek=ms; tab=Tab.Watch })
   Tab.Watch -> WatchScreen(s,modifier,onOpen={tab=Tab.Transcribe})
   Tab.Models -> ModelsScreen(modifier,s)
   Tab.Settings -> SettingsScreen(s,modifier,onModels={tab=Tab.Models})
  }
 }
 if(help) AlertDialog(onDismissRequest={help=false},title={Text("طريقة الاستخدام")},text={ Column(Modifier.verticalScroll(rememberScrollState())) { Guide() } },confirmButton={TextButton(onClick={help=false}){Text("تمام")}})
 // First launch with nothing installed: start where the user has to begin.
 LaunchedEffect(Unit) { if(s.uri==null && s.selectedModel.isBlank() && Models.files.value.isEmpty()) tab=Tab.Models }
}

// ───────────────────────── Transcribe ─────────────────────────

@Composable private fun TranscribeScreen(s: StudioState, modifier: Modifier, onSettings: ()->Unit, onModels: ()->Unit, onPlayCue: (Long)->Unit) {
 val context=LocalContext.current
 val scope=rememberCoroutineScope()
 var confirmStart by remember { mutableStateOf(false) }
 var confirmMedia by remember { mutableStateOf<Uri?>(null) }
 var exporting by remember { mutableStateOf(false) }
 val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
  if(uri!=null) {
   runCatching { context.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
   if(s.cues.isNotEmpty()) confirmMedia=uri else scope.launch { selectMedia(context,uri) }
  }
 }
 val problem = startProblem(s)
 val limit = if(s.options.maxChars>0) s.options.maxChars else 42
 val lines = s.options.lines
 val hasLong = !s.running && s.cues.any { c -> c.text.lines().size > lines || c.text.lines().any { it.codePointCount(0,it.length) > limit } }
 Column(modifier.padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
  Spacer(Modifier.height(2.dp))
  BatteryBanner()
  // File
  Card(Modifier.fillMaxWidth()) {
   Row(Modifier.padding(14.dp),verticalAlignment=Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
     Text("الملف",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
     Text(s.name,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleSmall)
    }
    FilledTonalButton(enabled=!s.running,onClick={ picker.launch(arrayOf("video/*","audio/*")) }) { Text(if(s.uri==null) "اختيار ملف" else "تغيير") }
   }
  }
  // Current setup, one tap to change it
  Row(horizontalArrangement=Arrangement.spacedBy(6.dp),modifier=Modifier.fillMaxWidth()) {
   AssistChip(onClick=if(s.selectedModel.isBlank()) onModels else onSettings,label={Text(if(s.selectedModel.isBlank()) "بدون نموذج" else Models.shortLabel(s.selectedModel),maxLines=1,overflow=TextOverflow.Ellipsis,style=LocalTextStyle.current.copy(textDirection=TextDirection.Ltr))},modifier=Modifier.weight(1.5f))
   AssistChip(onClick=onSettings,label={Text(languageName(s.options.language)+(if(s.options.translate) " ← EN" else ""),maxLines=1,overflow=TextOverflow.Ellipsis)},modifier=Modifier.weight(1f))
   AssistChip(onClick=onSettings,label={Text(qualityName(s.options.quality),maxLines=1)},modifier=Modifier.weight(.8f))
  }
  // Audio preparation before recognition
  Column {
   Text("تحسين الصوت قبل التفريغ",style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
   Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
    enhancements.forEachIndexed { index, (label, _) ->
     FilterChip(selected=s.options.enhance==index,enabled=!s.running,onClick={ Sessions.update { it.copy(options=it.options.copy(enhance=index)) } },label={Text(label)})
    }
   }
   Text(enhancements[s.options.enhance.coerceIn(0,3)].second,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
  }
  // Action
  if(s.running) {
   Card(Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceVariant)) {
    Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
     Text(s.status,style=MaterialTheme.typography.bodyMedium)
     LinearProgressIndicator(progress={s.progress/100f},modifier=Modifier.fillMaxWidth())
     OutlinedButton(onClick={context.startService(Intent(context,TranscriptionService::class.java).setAction(TranscriptionService.ACTION_CANCEL))},modifier=Modifier.fillMaxWidth()) { Text("إيقاف") }
    }
   }
  } else {
   val resume = s.resumeMs?.takeIf { s.cues.isNotEmpty() }
   if(resume!=null) {
    Button(enabled=problem==null,onClick={ start(context,permission,resume=true) },modifier=Modifier.fillMaxWidth().height(52.dp)) { Text("متابعة من ${Srt.time(resume)}",style=MaterialTheme.typography.titleMedium) }
    OutlinedButton(enabled=problem==null,onClick={ confirmStart=true },modifier=Modifier.fillMaxWidth()) { Text("ابدأ من البداية") }
   } else Button(enabled=problem==null,onClick={ if(s.cues.isNotEmpty()) confirmStart=true else start(context,permission) },modifier=Modifier.fillMaxWidth().height(52.dp)) { Text("ابدأ التفريغ",style=MaterialTheme.typography.titleMedium) }
   Text(problem ?: s.status,style=MaterialTheme.typography.bodySmall,color=if(problem!=null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
   if(s.selectedModel.isBlank()) TextButton(onClick=onModels) { Text("تنزيل نموذج ←") }
  }
  // Results
  var searching by rememberSaveable { mutableStateOf(false) }
  var query by rememberSaveable { mutableStateOf("") }
  var exportMenu by remember { mutableStateOf(false) }
  fun save(format: ExportFormat, share: Boolean) {
   exporting=true; val cues=s.cues.toList()
   scope.launch {
    val result=withContext(Dispatchers.IO) { runCatching { export(context,cues,s.name,format) } }
    exporting=false
    result.onSuccess { (name,uri) ->
     if(share) context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(format.mime).putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),"مشاركة الترجمة"))
     else Toast.makeText(context,"حُفظ في التنزيلات/WhisperStudio: $name",Toast.LENGTH_LONG).show()
    }.onFailure { Toast.makeText(context,"تعذّر الحفظ: ${it.message}",Toast.LENGTH_LONG).show() }
   }
  }
  Row(verticalAlignment=Alignment.CenterVertically) {
   Text("المقاطع · ${s.cues.size}",style=MaterialTheme.typography.titleSmall,modifier=Modifier.weight(1f))
   if(s.cues.isNotEmpty()) TextButton(onClick={ searching=!searching; if(!searching) query="" }) { Text(if(searching) "إغلاق البحث" else "بحث") }
   if(!s.running && s.cues.isNotEmpty()) Box {
    TextButton(enabled=!exporting,onClick={exportMenu=true}) { Text("حفظ ومشاركة ▾") }
    DropdownMenu(expanded=exportMenu,onDismissRequest={exportMenu=false}) {
     ExportFormat.entries.forEach { f -> DropdownMenuItem(text={Text("حفظ ${f.label}")},onClick={ exportMenu=false; save(f,false) }) }
     HorizontalDivider()
     DropdownMenuItem(text={Text("مشاركة SRT")},onClick={ exportMenu=false; save(ExportFormat.Srt,true) })
     DropdownMenuItem(text={Text("نسخ النص")},onClick={ exportMenu=false
      (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Transcript",Srt.renderText(s.cues)))
      Toast.makeText(context,"نُسخ النص",Toast.LENGTH_SHORT).show() })
    }
   }
  }
  if(searching) OutlinedTextField(value=query,onValueChange={query=it},singleLine=true,modifier=Modifier.fillMaxWidth(),
   placeholder={Text("ابحث في النص…")},supportingText={ if(query.isNotBlank()) Text("${s.cues.count { it.text.contains(query.trim(),ignoreCase=true) }} نتيجة") })
  if(hasLong) OutlinedButton(onClick={ val added=Sessions.splitLong(limit,lines); Toast.makeText(context,"أُعيد ترتيب الأسطر · +$added مقطع",Toast.LENGTH_SHORT).show() },modifier=Modifier.fillMaxWidth()) {
   Text("ترتيب الجمل الطويلة (${if(lines==2) "سطران" else "سطر"} × $limit حرف)")
  }
  if(s.cues.isEmpty() && !s.running) Card(Modifier.fillMaxWidth().weight(1f)) { Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp)) { Guide() } }
  else CueList(s,Modifier.weight(1f),editable=true,query=if(searching) query.trim() else "",onSelect=onPlayCue)
 }
 if(confirmStart) AlertDialog(onDismissRequest={confirmStart=false},title={Text("استبدال الترجمة الحالية؟")},text={Text("احفظ ملف SRT أولاً إن أردت الاحتفاظ بتعديلاتك.")},confirmButton={TextButton(onClick={confirmStart=false;start(context,permission)}){Text("تفريغ من جديد")}},dismissButton={TextButton(onClick={confirmStart=false}){Text("إبقاء التعديلات")}})
 confirmMedia?.let { uri -> AlertDialog(onDismissRequest={confirmMedia=null},title={Text("فتح ملف جديد؟")},text={Text("سيُمسح تفريغ الملف الحالي. احفظ SRT أولاً للاحتفاظ بالتعديلات.")},confirmButton={TextButton(onClick={confirmMedia=null; scope.launch { selectMedia(context,uri) }}){Text("فتح الملف")}},dismissButton={TextButton(onClick={confirmMedia=null}){Text("إبقاء الجلسة")}}) }
}

private fun startProblem(s: StudioState): String? = when {
 s.uri==null -> "اختر ملف فيديو أو صوت"
 s.selectedModel.isBlank() -> "حمّل نموذجاً من تبويب النماذج"
 s.selectedModel !in Models.files.value -> "النموذج المختار غير مثبت"
 Models.isEnglishOnly(s.selectedModel) && s.options.language !in setOf("auto","en") -> "هذا النموذج إنجليزي فقط · اختر نموذجاً متعدد اللغات"
 else -> null
}

private suspend fun selectMedia(context: Context, uri: Uri) {
 val name = withContext(Dispatchers.IO) {
  runCatching {
   context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    ?.use { if (it.moveToFirst()) it.getString(0) else null }
  }.getOrNull() ?: "ملف مختار"
 }
 Sessions.update {
  if (it.running) it else it.copy(uri = uri.toString(), name = name, cues = emptyList(), progress = 0, status = "جاهز للتفريغ", resumeMs = null)
 }
}
private fun start(context: Context, permission: ActivityResultLauncher<String>, resume: Boolean = false) {
 startProblem(Sessions.state.value)?.let { problem -> Sessions.update { it.copy(status = problem) }; return }
 runCatching { ContextCompat.startForegroundService(context, Intent(context, TranscriptionService::class.java).putExtra(TranscriptionService.EXTRA_RESUME, resume)) }
  .onSuccess {
   if (Build.VERSION.SDK_INT >= 33 &&
       ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
   }
  }
  .onFailure { error -> Sessions.update { it.copy(status = "تعذّر البدء: ${error.message.orEmpty()}") } }
}
private enum class ExportFormat(val label: String, val extension: String, val mime: String) {
 Srt("SRT", "srt", "application/x-subrip"),
 Vtt("VTT · للويب ويوتيوب", "vtt", "text/vtt"),
 Txt("TXT · نص فقط", "txt", "text/plain");
 fun render(cues: List<Cue>) = when(this) { Srt -> com.whisperstudio.Srt.render(cues); Vtt -> com.whisperstudio.Srt.renderVtt(cues); Txt -> com.whisperstudio.Srt.renderText(cues) }
}
private fun export(context: Context,cues: List<Cue>,source: String,format: ExportFormat): Pair<String,Uri> {
 val base=source.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}._-]"),"_").take(80).ifBlank { "subtitles" }
 val name="$base-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.${format.extension}"
 val resolver=context.contentResolver
 val uri=resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply {
  put(MediaStore.Downloads.DISPLAY_NAME,name); put(MediaStore.Downloads.MIME_TYPE,format.mime); put(MediaStore.Downloads.RELATIVE_PATH,"Download/WhisperStudio"); put(MediaStore.Downloads.IS_PENDING,1)
 })?:error("Cannot create subtitle file")
 try {
  resolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(format.render(cues)) }?:error("Cannot write subtitle file")
  resolver.update(uri,ContentValues().apply { put(MediaStore.Downloads.IS_PENDING,0) },null,null)
 } catch(e: Exception) { resolver.delete(uri,null,null); throw e }
 return name to uri
}

// ───────────────────────── Watch ─────────────────────────

private object Playback {
 val position = kotlinx.coroutines.flow.MutableStateFlow(0L)
 var seek: ((Long) -> Unit)? = null
 /** Requested from another tab before the player exists. */
 var pendingSeek: Long? = null
}

private class CueTimeline(private val cues: List<Cue>) {
 private val latestEnd = LongArray(cues.size)
 init {
  var end = 0L
  for (index in cues.indices) {
   end = maxOf(end, cues[index].endMs)
   latestEnd[index] = end
  }
 }
 fun textAt(position: Long): String {
  var low = 0
  var high = cues.size
  while (low < high) {
   val middle = (low + high) / 2
   if (cues[middle].startMs <= position) low = middle + 1 else high = middle
  }
  var first = low
  while (first > 0 && latestEnd[first - 1] > position) first--
  if (first == low) return ""
  return (first until low).asSequence().map(cues::get)
   .filter { it.endMs > position }.joinToString("\n") { it.text }
 }
 /** Index of the last cue that has started, or -1. */
 fun indexAt(position: Long): Int {
  var low = 0; var high = cues.size
  while (low < high) { val m = (low + high) / 2; if (cues[m].startMs <= position) low = m + 1 else high = m }
  return low - 1
 }
}

@Composable private fun WatchScreen(s: StudioState, modifier: Modifier, onOpen: ()->Unit) {
 if (s.uri == null) {
  Column(modifier.padding(24.dp),verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally) {
   Text("لا يوجد ملف للمشاهدة",style=MaterialTheme.typography.titleMedium)
   Spacer(Modifier.height(8.dp))
   Button(onClick=onOpen) { Text("اختر ملفاً من تبويب التفريغ") }
  }
  return
 }
 Column(modifier) {
  MediaPlayer(s)
  val position = Playback.position.collectAsStateWithLifecycle()
  val timeline = remember(s.cues) { CueTimeline(s.cues) }
  val current by remember(timeline) { derivedStateOf { timeline.textAt(position.value) } }
  Surface(color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.fillMaxWidth().heightIn(min=72.dp)) {
   Text(current.ifBlank { if(s.cues.isEmpty()) "لا توجد ترجمة بعد · ابدأ التفريغ من التبويب الأول" else "…" },
    modifier=Modifier.padding(16.dp).fillMaxWidth(),style=MaterialTheme.typography.titleMedium.copy(textDirection=TextDirection.Content),textAlign=TextAlign.Center)
  }
  CueList(s,Modifier.weight(1f).padding(horizontal=12.dp),editable=false,follow=true,onSelect={ Playback.seek?.invoke(it) })
 }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable private fun MediaPlayer(s: StudioState) {
 val context=LocalContext.current
 val owner=LocalLifecycleOwner.current
 val player=remember(s.uri) { ExoPlayer.Builder(context).build().apply { setMediaItem(MediaItem.fromUri(s.uri!!));prepare() } }
 var error by remember(s.uri) { mutableStateOf<String?>(null) }
 DisposableEffect(player, owner) {
  Playback.pendingSeek?.let { player.seekTo(it); player.play(); Playback.pendingSeek = null }
  Playback.position.value = player.currentPosition
  Playback.seek = { player.seekTo(it); Playback.position.value = it }
  val observer = LifecycleEventObserver { _, event ->
   if (event == Lifecycle.Event.ON_STOP) player.pause()
  }
  val listener = object : Player.Listener {
   override fun onPlayerError(e: androidx.media3.common.PlaybackException) {
    error = e.localizedMessage
   }
   override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
    Playback.position.value = newPosition.positionMs
   }
  }
  player.addListener(listener)
  owner.lifecycle.addObserver(observer)
  onDispose {
   Playback.seek = null
   owner.lifecycle.removeObserver(observer)
   player.removeListener(listener)
   player.release()
  }
 }
 LaunchedEffect(player, owner) {
  owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
   while (isActive) {
    if (player.isPlaying) Playback.position.value = player.currentPosition
    delay(if (player.isPlaying) 50 else 250)
   }
  }
 }
 val position = Playback.position.collectAsStateWithLifecycle()
 val timeline = remember(s.cues) { CueTimeline(s.cues) }
 val text by remember(timeline) { derivedStateOf { timeline.textAt(position.value) } }
 // Video surfaces and transport controls stay left-to-right.
 CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
  Box(Modifier.fillMaxWidth().aspectRatio(16f/9f).background(Color.Black)) {
   AndroidView(factory={PlayerView(it).apply { this.player=player; useController=true }},update={it.player=player},modifier=Modifier.fillMaxSize())
   if(text.isNotBlank()) Text(text,maxLines=3,overflow=TextOverflow.Ellipsis,modifier=Modifier.align(Alignment.BottomCenter).padding(bottom=42.dp,start=12.dp,end=12.dp).background(Color.Black.copy(alpha=.72f),RoundedCornerShape(6.dp)).padding(horizontal=8.dp,vertical=4.dp),color=Color.White,style=MaterialTheme.typography.bodyLarge.copy(textDirection=TextDirection.Content),textAlign=TextAlign.Center)
   error?.let {Text(it,Modifier.align(Alignment.Center).background(Color.Black).padding(8.dp),color=MaterialTheme.colorScheme.error)}
  }
 }
}

// ───────────────────────── Cue list & editor ─────────────────────────

@Composable private fun CueList(s: StudioState, modifier: Modifier, editable: Boolean, follow: Boolean = false, query: String = "", onSelect: (Long)->Unit) {
 val position = Playback.position.collectAsStateWithLifecycle()
 var editing by remember { mutableStateOf<Cue?>(null) }
 val list = rememberLazyListState()
 val shown = remember(s.cues, query) { s.cues.withIndex().filter { query.isEmpty() || it.value.text.contains(query, ignoreCase = true) } }
 // While transcribing, keep the newest cue in view unless the user scrolled up.
 var seen by remember { mutableIntStateOf(s.cues.size) }
 LaunchedEffect(s.cues.size) {
  val lastVisible = list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
  if (s.running && query.isEmpty() && s.cues.isNotEmpty() && lastVisible >= seen - 2) list.animateScrollToItem(s.cues.lastIndex)
  seen = s.cues.size
 }
 if (follow) {
  val timeline = remember(s.cues) { CueTimeline(s.cues) }
  val active by remember(timeline) { derivedStateOf { timeline.indexAt(position.value) } }
  LaunchedEffect(active) { if (active >= 0 && !list.isScrollInProgress) list.animateScrollToItem((active - 1).coerceAtLeast(0)) }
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
      Text("${i+1}  ·  ${range(c.startMs,c.endMs)}",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.secondary)
      // Each line follows its own script: English left-to-right, Arabic right-to-left.
      Text(c.text,style=MaterialTheme.typography.bodyLarge.copy(textDirection=TextDirection.Content),modifier=Modifier.fillMaxWidth())
     }
     if(editable) TextButton(onClick={editing=c},enabled=!s.running) {Text("تعديل")}
    }
   }
  }
 }
 editing?.let { c -> CueEditor(c,onDismiss={editing=null},onSave={Sessions.edit(it);editing=null},onDelete={Sessions.delete(c.id);editing=null},onMerge={Sessions.merge(c.id);editing=null},canMerge=s.cues.lastOrNull()?.id!=c.id) }
}
@Composable private fun CueEditor(c: Cue,onDismiss:()->Unit,onSave:(Cue)->Unit,onDelete:()->Unit,onMerge:()->Unit,canMerge: Boolean) {
 var text by remember(c.id) { mutableStateOf(c.text) }; var start by remember(c.id) { mutableStateOf(Srt.time(c.startMs)) }; var end by remember(c.id) { mutableStateOf(Srt.time(c.endMs)) }
 val a=Srt.parse(start);val b=Srt.parse(end);val valid=a!=null&&b!=null&&b>a&&text.isNotBlank()
 AlertDialog(onDismissRequest=onDismiss,title={Text("تعديل المقطع")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
  OutlinedTextField(value=text,onValueChange={text=it},label={Text("النص")},textStyle=LocalTextStyle.current.copy(textDirection=TextDirection.Content))
  TimeField("البداية",start,{start=it}); TimeField("النهاية",end,{end=it})
  if(!valid) Text("الصيغة HH:MM:SS,mmm والنهاية بعد البداية.",color=MaterialTheme.colorScheme.error)
  Row { TextButton(onClick=onDelete) { Text("حذف",color=MaterialTheme.colorScheme.error) }; TextButton(onClick=onMerge,enabled=canMerge) {Text("دمج مع التالي")} }
 }},confirmButton={TextButton(enabled=valid,onClick={onSave(c.copy(startMs=a!!,endMs=b!!,text=text.trim()))}){Text("حفظ")}},dismissButton={TextButton(onClick=onDismiss){Text("إلغاء")}})
}
@Composable private fun TimeField(label: String,value: String,onChange:(String)->Unit) {
 Column {
  OutlinedTextField(value=value,onValueChange=onChange,label={Text(label)},singleLine=true,textStyle=LocalTextStyle.current.copy(textDirection=TextDirection.Ltr))
  Row { TextButton(onClick={Srt.parse(value)?.let {onChange(Srt.time((it-100).coerceAtLeast(0)))}}) {Text("−100 ms")}; TextButton(onClick={Srt.parse(value)?.let {onChange(Srt.time(it+100))}}) {Text("+100 ms")} }
 }
}

// ───────────────────────── Models ─────────────────────────

@Composable private fun ModelsScreen(modifier: Modifier, s: StudioState) {
 val files by Models.files.collectAsStateWithLifecycle(); val transfers by Models.transfers.collectAsStateWithLifecycle()
 val importer=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {it?.let(Models::importLocal)}
 var delete by remember {mutableStateOf<String?>(null)}
 val specs=Models.catalog+files.filter { f->Models.catalog.none {it.file==f} }.map {ModelSpec(it,it.removePrefix("ggml-").removeSuffix(".bin"),"محلي")}
 LazyColumn(modifier.padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(10.dp),contentPadding=PaddingValues(vertical=12.dp)) {
  item { BatteryBanner() }
  item {
   Text("للعربي على S23 Ultra: ابدأ بـ Small للسرعة، أو Large v3 Turbo للدقة. للروسي: Turbo أو النموذج المخصص للروسية.",style=MaterialTheme.typography.bodyMedium)
   Spacer(Modifier.height(6.dp))
   OutlinedButton(onClick={importer.launch(arrayOf("application/octet-stream","*/*"))}){Text("استيراد نموذج .bin من الجهاز")}
  }
  ModelGroup.entries.forEach { group ->
   val inGroup = specs.filter { it.group == group }
   if (inGroup.isEmpty()) return@forEach
   item(key="h-${group.name}") {
    Column(Modifier.padding(top=8.dp)) {
     Text(group.title,style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.primary)
     Text(group.note,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
   }
   items(inGroup,key={it.file}) { m ->
    val t=transfers[m.file];val installed=m.file in files;val selected=s.selectedModel==m.file
    Card(Modifier.fillMaxWidth(),colors=if(selected) CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors()) {
     Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
      Row(verticalAlignment=Alignment.CenterVertically) {
       Text(m.label,fontWeight=FontWeight.SemiBold,modifier=Modifier.weight(1f))
       if(m.recommended) Text("موصى به",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.secondary)
      }
      if(m.note.isNotBlank()) Text(m.note,style=MaterialTheme.typography.bodySmall)
      Text("${m.size} · ${m.file}",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
      if(t?.busy==true) {
       if(t.progress>0) LinearProgressIndicator(progress={t.progress},modifier=Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
       Text(t.message,style=MaterialTheme.typography.bodySmall)
       TextButton(onClick={Models.cancel(m.file)}){Text("إلغاء")}
      } else if(installed) Row {
       if(selected) Text("المستخدم الآن",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary,modifier=Modifier.align(Alignment.CenterVertically).padding(end=12.dp))
       else TextButton(enabled=!s.running,onClick={Models.select(m.file)}){Text("استخدام")}
       TextButton(enabled=!s.running,onClick={delete=m.file}){Text("حذف")}
      } else {
       t?.message?.takeIf {it.isNotBlank()}?.let {Text(it,style=MaterialTheme.typography.bodySmall)}
       val partial=Models.partialBytes(m.file)
       if(m.url!=null) Button(onClick={Models.download(m)}){Text(if(partial>0) "متابعة التنزيل (${partial/1048576} MB)" else "تنزيل")}
      }
     }
    }
   }
  }
 }
 delete?.let {name->AlertDialog(onDismissRequest={delete=null},title={Text("حذف النموذج؟")},text={Text(name)},confirmButton={TextButton(onClick={Models.delete(name);delete=null}){Text("حذف")}},dismissButton={TextButton(onClick={delete=null}){Text("إلغاء")}})}
}

// ───────────────────────── Settings ─────────────────────────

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
  Section("النموذج واللغة") {
   SettingRow("النموذج", if(s.selectedModel.isBlank()) "لم يُختر" else Models.label(s.selectedModel)) {
    Box {
     TextButton(enabled=enabled,onClick={ if(files.isEmpty()) onModels() else pickModel=true }) { Text(if(files.isEmpty()) "تنزيل" else "تغيير") }
     DropdownMenu(expanded=pickModel,onDismissRequest={pickModel=false}) {
      files.forEach { f -> DropdownMenuItem(text={Text(Models.label(f))},onClick={ Models.select(f); pickModel=false }) }
     }
    }
   }
   SettingRow("لغة الكلام", languageName(o.language)) { TextButton(enabled=enabled,onClick={pickLanguage=true}) { Text("تغيير") } }
   Hint("«تلقائي» يكتشف اللغة من أول مقطع ثم يثبّتها. اختيارها يدوياً أدق لو بداية الملف موسيقى أو صمت.")
   Toggle("ترجمة إلى الإنجليزية","يكتب الترجمة الإنجليزية بدل النص الأصلي. نماذج Turbo ضعيفة في الترجمة؛ استخدم Small أو Medium أو Large v3.",o.translate,enabled) { v -> set { it.copy(translate=v) } }
   OutlinedTextField(value=o.prompt,onValueChange={ v -> set { it.copy(prompt=v.take(300)) } },enabled=enabled,
    label={Text("أسماء ومصطلحات (اختياري)")},placeholder={Text("مثال: WhisperStudio، Samsung، سمو الأمير…")},
    supportingText={Text("يساعد النموذج يكتب الأسماء والمصطلحات صح. اكتب كلمات قليلة مفصولة بفواصل.")},
    modifier=Modifier.fillMaxWidth(),maxLines=3)
   if(Models.isEnglishOnly(s.selectedModel) && o.language !in setOf("auto","en")) Text("النموذج الحالي إنجليزي فقط.",color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
  }
  Section("الجودة والسرعة") {
   Text("الوضع",style=MaterialTheme.typography.bodyMedium)
   Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
    (0..2).forEach { q -> FilterChip(selected=o.quality==q,onClick={set { it.copy(quality=q) }},enabled=enabled,label={Text(qualityName(q))}) }
   }
   Hint(when(o.quality) {
    0 -> "قراءة واحدة لكل مقطع ونافذة مُرمّز أقصر للمقاطع القصيرة. الأسرع، وقد يخطئ في الكلام غير الواضح."
    1 -> "قراءة واحدة، ويعيد فك المقطع فقط إذا بدا خاطئاً أو مكرراً. أفضل توازن، وهو المقترح."
    else -> "بحث شعاعي (Beam 5) بين عدة احتمالات. أدق قليلاً وأبطأ بمرتين إلى ثلاث."
   })
   Text("عدد الأنوية · تلقائي يتكيّف مع الخلفية (الآن ${Cpu.performanceCores})",style=MaterialTheme.typography.bodyMedium)
   Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
    listOf(0,3,4,5,6,8).forEach { n -> FilterChip(selected=o.threads==n,onClick={set { it.copy(threads=n) }},enabled=enabled,label={Text(if(n==0) "تلقائي" else "$n")}) }
   }
   Hint("الأنوية الكبيرة فقط أسرع عادة؛ الأنوية الموفّرة للطاقة تبطئ الباقي.")
   Toggle("تسريع Vulkan · تجريبي",o.vulkanHint(),o.gpu,enabled) { v -> set { it.copy(gpu=v) } }
  }
  Section("الصمت والتوقيت") {
   Toggle("تخطّي الصمت · Silero","يكشف الكلام في الملف كله ثم يقطّع على السكتات الحقيقية، فيسرّع ويمنع قطع الكلمات.",o.vad,enabled) { v -> set { it.copy(vad=v) } }
   if(o.vad) {
    Text("الحساسية: ${listOf("منخفضة","متوسطة","عالية · للهمس")[o.sensitivity]}",style=MaterialTheme.typography.bodyMedium)
    Slider(value=o.sensitivity.toFloat(),onValueChange={v->set { it.copy(sensitivity=v.toInt()) }},steps=1,valueRange=0f..2f,enabled=enabled)
    Toggle("ضبط التوقيت على الكلام","يقصّ بداية ونهاية كل مقطع على حدود الكلام المكتشف، فلا تظهر الترجمة قبل الكلام أو تبقى بعده.",o.snap,enabled) { v -> set { it.copy(snap=v) } }
   }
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
   Toggle("مرور ثانٍ للأصوات الفائتة","بعد التفريغ يعود للأماكن التي فيها صوت يشبه الكلام ولم يُكتب لها شيء، ويعيد تفريغها بعد رفع الصوت. يضيف وقتاً قليلاً.",o.secondPass,enabled && o.vad) { v -> set { it.copy(secondPass=v) } }
  }
  Section("العمل في الخلفية") {
   val exempt = rememberBatteryExempt()
   SettingRow("استثناء من تحسين البطارية", if(exempt) "مفعّل · التفريغ والتنزيل يكملان والشاشة مطفأة" else "غير مفعّل · قد يوقف أندرويد التطبيق في الخلفية") {
    if(!exempt) TextButton(onClick={ Power.request(context) }) { Text("السماح") }
   }
   Hint("في سامسونج أيضاً: الإعدادات ← العناية بالجهاز ← البطارية ← حدود استخدام الخلفية، وتأكد أن WhisperStudio ليس ضمن التطبيقات النائمة.")
  }
  Section("الخصوصية") {
   Hint("كل التفريغ يتم على جهازك. الإنترنت يُستخدم فقط لتنزيل النماذج.")
  }
 }
 if(pickLanguage) AlertDialog(onDismissRequest={pickLanguage=false},title={Text("لغة الكلام")},text={
  LazyColumn(Modifier.heightIn(max=420.dp)) {
   items(languages,key={it.first}) { (code,label) ->
    Row(Modifier.fillMaxWidth().clickable { set { it.copy(language=code) }; pickLanguage=false }.padding(vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
     RadioButton(selected=o.language==code,onClick=null)
     Text(label,Modifier.padding(start=10.dp).weight(1f))
     Text(code,style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
   }
  }
 },confirmButton={TextButton(onClick={pickLanguage=false}){Text("إغلاق")}})
}
private fun Options.vulkanHint() = if(gpu) "قد يكون أبطأ من المعالج على بعض الأجهزة؛ يعود للمعالج تلقائياً عند الفشل." else "المعالج مع Flash Attention هو الأسرع والأكثر ثباتاً عادة."

@Composable private fun Section(title: String, content: @Composable ColumnScope.()->Unit) {
 Card(Modifier.fillMaxWidth()) {
  Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
   Text(title,style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.primary)
   content()
  }
 }
}
@Composable private fun SettingRow(label: String, value: String, action: @Composable ()->Unit) {
 Row(verticalAlignment=Alignment.CenterVertically) {
  Column(Modifier.weight(1f)) { Text(label,style=MaterialTheme.typography.bodyMedium); Text(value,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis) }
  action()
 }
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
  Step("5","حفظ","«حفظ SRT» يحفظ الترجمة في مجلد التنزيلات/WhisperStudio.")
  Text("نصائح",style=MaterialTheme.typography.titleSmall)
  Hint("• الجمل الطويلة تتقسم تلقائياً حسب «أقصى طول للسطر» في الإعدادات. للتفريغ القديم اضغط «تقسيم الجمل الطويلة».")
  Hint("• الأسرع: Small Q8 + وضع سريع. الأدق: Large v3 Turbo + وضع دقيق. Medium أبطأ من Turbo وأقل دقة.")
  Hint("• أضف الأسماء والمصطلحات المتكررة في الإعدادات ليكتبها النموذج صح.")
  Hint("• «حفظ ومشاركة» يصدّر SRT أو VTT أو نصاً، أو يشارك الملف مباشرة.")
  Hint("• إذا ضاع كلام هادئ أو همس: اختر «همس» في تحسين الصوت. وللضوضاء الثابتة اختر «ضوضاء».")
  Hint("• إذا أوقف أندرويد التفريغ، يستأنف التطبيق تلقائياً من آخر مقطع.")
  Hint("• اضغط «السماح» في بطاقة البطارية مرة واحدة؛ بعدها يكمل التفريغ والتنزيل والشاشة مطفأة.")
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
 fun exempt(context: Context) = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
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
