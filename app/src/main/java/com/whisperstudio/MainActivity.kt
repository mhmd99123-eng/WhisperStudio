package com.whisperstudio

import android.Manifest
import android.content.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.content.pm.PackageManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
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
   MaterialTheme(colorScheme=darkColorScheme(primary=Color(0xFF9EBBFF),secondary=Color(0xFF83D4BC),background=Color(0xFF10131C),surface=Color(0xFF181D29))) { Studio() }
  }
 }
}
@Composable private fun Studio() {
 val context=LocalContext.current
 val s by Sessions.state.collectAsStateWithLifecycle()
 var models by remember { mutableStateOf(false) }
 var confirmStart by remember { mutableStateOf(false) }
 var confirmMedia by remember { mutableStateOf<Uri?>(null) }
 val scope=rememberCoroutineScope()
 val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
 val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
  if(uri!=null) {
   runCatching { context.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION) }
   if(s.cues.isNotEmpty()) confirmMedia=uri else scope.launch { selectMedia(context,uri) }
  }
 }
 var exporting by remember { mutableStateOf(false) }
 Scaffold(modifier=Modifier.fillMaxSize(),topBar={
  Surface { Row(Modifier.fillMaxWidth().statusBarsPadding().padding(16.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
   Column { Text("WhisperStudio",style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold); Text("OFFLINE SUBTITLE WORKSPACE",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.secondary) }
   TextButton(onClick={ models=!models }) { Text(if(models) "Studio" else "Models") }
  } }
 }) { insets ->
  if(models) { ModelsScreen(Modifier.padding(insets),s.running); return@Scaffold }
  Column(Modifier.padding(insets).padding(horizontal=12.dp).fillMaxSize()) {
   Row(verticalAlignment=Alignment.CenterVertically) {
    OutlinedButton(enabled=!s.running,onClick={ picker.launch(arrayOf("video/*","audio/*")) }) { Text("Open media") }
    Text(s.name,Modifier.padding(start=10.dp).weight(1f),maxLines=1,style=MaterialTheme.typography.bodySmall)
   }
   if(s.uri!=null) MediaPreview(s) else Box(Modifier.fillMaxWidth().height(150.dp).background(MaterialTheme.colorScheme.surface),contentAlignment=Alignment.Center) { Text("Open a video or audio file",color=MaterialTheme.colorScheme.onSurfaceVariant) }
   var controls by remember { mutableStateOf(true) }
   TextButton(onClick={ controls=!controls }) { Text(if(controls) "Hide transcription settings ▴" else "Transcription settings ▾") }
   if(controls) Settings(s)
   Text(s.status,style=MaterialTheme.typography.bodySmall,modifier=Modifier.padding(vertical=4.dp))
   if(s.running) LinearProgressIndicator(progress={s.progress/100f},modifier=Modifier.fillMaxWidth())
   Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
    Button(enabled=s.uri!=null && s.selectedModel.isNotBlank() && !s.running,onClick={ if(s.cues.isNotEmpty()) confirmStart=true else start(context,permission) }) { Text("Transcribe") }
    if(s.running) OutlinedButton(onClick={context.startService(Intent(context,TranscriptionService::class.java).setAction(TranscriptionService.ACTION_CANCEL))}) { Text("Cancel") }
    else {
     OutlinedButton(enabled=s.cues.isNotEmpty()&&!exporting,onClick={ exporting=true; val cues=s.cues.toList(); scope.launch { val result=withContext(Dispatchers.IO) { runCatching { export(context,cues,s.name) } }; exporting=false; Toast.makeText(context,result.fold({"Saved to Downloads: $it"},{"Export failed: ${it.message}"}),Toast.LENGTH_LONG).show() } }) { Text("Save .srt") }
     TextButton(enabled=s.cues.isNotEmpty(),onClick={ (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Transcript",s.cues.joinToString("\n") {it.text})); Toast.makeText(context,"Transcript copied",Toast.LENGTH_SHORT).show() }) { Text("Copy text") }
    }
   }
   HorizontalDivider()
   Text("SUBTITLE EDITOR · ${s.cues.size} CUES",style=MaterialTheme.typography.labelSmall,modifier=Modifier.padding(vertical=8.dp))
   CueList(s,Modifier.weight(1f))
  }
 }
 if(confirmStart) AlertDialog(onDismissRequest={confirmStart=false},title={Text("Replace current subtitles?")},text={Text("Export your edits first if you want to keep a separate copy.")},confirmButton={TextButton(onClick={confirmStart=false;start(context,permission)}){Text("Transcribe again")}},dismissButton={TextButton(onClick={confirmStart=false}){Text("Keep edits")}})
 confirmMedia?.let { uri -> AlertDialog(onDismissRequest={confirmMedia=null},title={Text("Open a new media file?")},text={Text("This clears the current subtitle session. Save your .srt first to keep these edits.")},confirmButton={TextButton(onClick={confirmMedia=null; scope.launch { selectMedia(context,uri) }}){Text("Open file")}},dismissButton={TextButton(onClick={confirmMedia=null}){Text("Keep session")}}) }
}
private suspend fun selectMedia(context: Context, uri: Uri) {
 val name = withContext(Dispatchers.IO) {
  runCatching {
   context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    ?.use { if (it.moveToFirst()) it.getString(0) else null }
  }.getOrNull() ?: "Selected media"
 }
 Sessions.update {
  if (it.running) it else it.copy(uri = uri.toString(), name = name, cues = emptyList(), progress = 0, status = "Ready to transcribe")
 }
}
private fun start(context: Context, permission: androidx.activity.result.ActivityResultLauncher<String>) {
 val session = Sessions.state.value
 if (session.selectedModel.contains(".en") && session.options.language == "ar") {
  Sessions.update { it.copy(status = "Select the multilingual model for Arabic") }
  return
 }
 runCatching { ContextCompat.startForegroundService(context, Intent(context, TranscriptionService::class.java)) }
  .onSuccess {
   if (Build.VERSION.SDK_INT >= 33 &&
       ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
   }
  }
  .onFailure { error -> Sessions.update { it.copy(status = "Cannot start: ${error.message.orEmpty()}") } }
}
private fun export(context: Context,cues: List<Cue>,source: String): String {
 val base=source.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}._-]"),"_").take(80).ifBlank { "subtitles" }
 val name="$base-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.srt"
 val resolver=context.contentResolver
 val uri=resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply {
  put(MediaStore.Downloads.DISPLAY_NAME,name); put(MediaStore.Downloads.MIME_TYPE,"application/x-subrip"); put(MediaStore.Downloads.RELATIVE_PATH,"Download/WhisperStudio"); put(MediaStore.Downloads.IS_PENDING,1)
 })?:error("Cannot create subtitle file")
 try {
  resolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(Srt.render(cues)) }?:error("Cannot write subtitle file")
  resolver.update(uri,ContentValues().apply { put(MediaStore.Downloads.IS_PENDING,0) },null,null)
 } catch(e: Exception) { resolver.delete(uri,null,null); throw e }
 return name
}
@Composable private fun Settings(s: StudioState) {
 val files by Models.files.collectAsStateWithLifecycle()
 var expanded by remember { mutableStateOf(false) }
 Column(Modifier.heightIn(max=240.dp).verticalScroll(rememberScrollState())) {
  Box {
   OutlinedButton(enabled=!s.running,onClick={expanded=true},modifier=Modifier.fillMaxWidth()) { Text(s.selectedModel.ifBlank {"Select a model in Models"},maxLines=1) }
   DropdownMenu(expanded=expanded,onDismissRequest={expanded=false}) { files.forEach { file -> DropdownMenuItem(text={Text(file)},onClick={ Sessions.update {it.copy(selectedModel=file)};expanded=false }) } }
  }
  OptionSwitch("Skip silence · Silero in Fast mode",s.options.vad,!s.running) { value -> Sessions.update {it.copy(options=it.options.copy(vad=value))} }
  if(s.options.vad) {
   Text("Sensitivity: ${listOf("Low","Medium","Whisper-Sensitive")[s.options.sensitivity]}",style=MaterialTheme.typography.bodySmall)
   Slider(value=s.options.sensitivity.toFloat(),onValueChange={v->Sessions.update {it.copy(options=it.options.copy(sensitivity=v.toInt()))}},steps=1,valueRange=0f..2f,enabled=!s.running)
  }
  OptionSwitch("Whisper / low-volume boost",s.options.boost,!s.running) {v->Sessions.update {it.copy(options=it.options.copy(boost=v))} }
  OptionSwitch("Vulkan acceleration · optional",s.options.gpu,!s.running) {v->Sessions.update {it.copy(options=it.options.copy(gpu=v))} }
  OptionSwitch(if(s.options.accurate) "High accuracy · beam 5" else "Fast · prioritize speech",s.options.accurate,!s.running) {v->Sessions.update {it.copy(options=it.options.copy(accurate=v))} }
  Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
   Text("Language",style=MaterialTheme.typography.bodySmall)
   listOf("auto" to "Auto","en" to "English","ar" to "العربية").forEach { (code,label) -> FilterChip(selected=s.options.language==code,onClick={Sessions.update {it.copy(options=it.options.copy(language=code))}},enabled=!s.running,label={Text(label)}) }
  }
  if(s.selectedModel.contains(".en") && s.options.language=="ar") Text("Arabic requires a multilingual model.",color=MaterialTheme.colorScheme.error)
 }
}
@Composable private fun OptionSwitch(label: String,value: Boolean,enabled: Boolean,onChange:(Boolean)->Unit) {
 Row(Modifier.fillMaxWidth().heightIn(min=40.dp),verticalAlignment=Alignment.CenterVertically) { Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall); Switch(checked=value,onCheckedChange=onChange,enabled=enabled) }
}
private object Playback {
 val position = kotlinx.coroutines.flow.MutableStateFlow(0L)
 var seek: ((Long) -> Unit)? = null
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
}
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable private fun MediaPreview(s: StudioState) {
 val context=LocalContext.current
 val owner=LocalLifecycleOwner.current
 val player=remember(s.uri) { ExoPlayer.Builder(context).build().apply { setMediaItem(MediaItem.fromUri(s.uri!!));prepare() } }
 var error by remember(s.uri) { mutableStateOf<String?>(null) }
 DisposableEffect(player, owner) {
  Playback.position.value = player.currentPosition
  Playback.seek = player::seekTo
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
    delay(if (player.isPlaying) 75 else 250)
   }
  }
 }
 val position = Playback.position.collectAsStateWithLifecycle()
 val timeline = remember(s.cues) { CueTimeline(s.cues) }
 val text by remember(timeline) { derivedStateOf { timeline.textAt(position.value) } }
 Box(Modifier.fillMaxWidth().height(180.dp).background(Color.Black)) {
  AndroidView(factory={PlayerView(it).apply { this.player=player; useController=true }},update={it.player=player},modifier=Modifier.fillMaxSize())
  if(text.isNotBlank()) Text(text,Modifier.align(Alignment.BottomCenter).padding(bottom=38.dp,start=10.dp,end=10.dp).background(Color.Black.copy(alpha=.75f)).padding(5.dp),color=Color.White,style=MaterialTheme.typography.bodyMedium)
  error?.let {Text(it,Modifier.align(Alignment.Center).background(Color.Black).padding(8.dp),color=MaterialTheme.colorScheme.error)}
 }
}
@Composable private fun CueList(s: StudioState,modifier: Modifier) {
 val position = Playback.position.collectAsStateWithLifecycle()
 var editing by remember { mutableStateOf<Cue?>(null) }
 if(s.cues.isEmpty()) Box(modifier.fillMaxWidth(),contentAlignment=Alignment.Center) { Text("Your subtitles will appear here as each window completes.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant) }
 else LazyColumn(modifier,verticalArrangement=Arrangement.spacedBy(6.dp),contentPadding=PaddingValues(bottom=16.dp)) {
  itemsIndexed(s.cues,key={_,c->c.id}) { i,c ->
   val active by remember(c.startMs, c.endMs) {
    derivedStateOf { position.value >= c.startMs && position.value < c.endMs }
   }
   Surface(color=if(active)MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,shape=MaterialTheme.shapes.medium,modifier=Modifier.fillMaxWidth().clickable {Playback.seek?.invoke(c.startMs)}) {
    Row(Modifier.padding(10.dp),verticalAlignment=Alignment.CenterVertically) {
     Column(Modifier.weight(1f)) { Text("${i+1} · ${Srt.time(c.startMs)} → ${Srt.time(c.endMs)}",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.secondary); Text(c.text,style=MaterialTheme.typography.bodyMedium) }
     TextButton(onClick={editing=c},enabled=!s.running) {Text("Edit")}
    }
   }
  }
 }
 editing?.let { c -> CueEditor(c,onDismiss={editing=null},onSave={Sessions.edit(it);editing=null},onDelete={Sessions.delete(c.id);editing=null},onMerge={Sessions.merge(c.id);editing=null},canMerge=s.cues.lastOrNull()?.id!=c.id) }
}
@Composable private fun CueEditor(c: Cue,onDismiss:()->Unit,onSave:(Cue)->Unit,onDelete:()->Unit,onMerge:()->Unit,canMerge: Boolean) {
 var text by remember(c.id) { mutableStateOf(c.text) }; var start by remember(c.id) { mutableStateOf(Srt.time(c.startMs)) }; var end by remember(c.id) { mutableStateOf(Srt.time(c.endMs)) }
 val a=Srt.parse(start);val b=Srt.parse(end);val valid=a!=null&&b!=null&&b>a&&text.isNotBlank()
 AlertDialog(onDismissRequest=onDismiss,title={Text("Edit subtitle")},text={Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
  OutlinedTextField(value=text,onValueChange={text=it},label={Text("Subtitle text")})
  TimeField("Start",start,{start=it}); TimeField("End",end,{end=it})
  if(!valid) Text("Use HH:MM:SS,mmm. End must follow start.",color=MaterialTheme.colorScheme.error)
  Row { TextButton(onClick=onDelete) { Text("Delete",color=MaterialTheme.colorScheme.error) }; TextButton(onClick=onMerge,enabled=canMerge) {Text("Merge next")} }
 }},confirmButton={TextButton(enabled=valid,onClick={onSave(c.copy(startMs=a!!,endMs=b!!,text=text.trim()))}){Text("Save")}},dismissButton={TextButton(onClick=onDismiss){Text("Cancel")}})
}
@Composable private fun TimeField(label: String,value: String,onChange:(String)->Unit) {
 Column { OutlinedTextField(value=value,onValueChange=onChange,label={Text("$label · HH:MM:SS,mmm")},singleLine=true)
 Row { TextButton(onClick={Srt.parse(value)?.let {onChange(Srt.time((it-100).coerceAtLeast(0)))}}) {Text("−100 ms")}; TextButton(onClick={Srt.parse(value)?.let {onChange(Srt.time(it+100))}}) {Text("+100 ms")} }
 }
}
@Composable private fun ModelsScreen(modifier: Modifier,running: Boolean) {
 val files by Models.files.collectAsStateWithLifecycle(); val transfers by Models.transfers.collectAsStateWithLifecycle()
 val importer=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {it?.let(Models::importLocal)}
 var delete by remember {mutableStateOf<String?>(null)}
 LazyColumn(modifier.fillMaxSize().padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(bottom=24.dp)) {
  item {Text("Models",style=MaterialTheme.typography.headlineMedium);Text("For Arabic, start with Base for speed or Small for a balance of speed and accuracy. Download once, then transcribe offline.",style=MaterialTheme.typography.bodyMedium); OutlinedButton(onClick={importer.launch(arrayOf("application/octet-stream","*/*"))}){Text("Import Local .bin Model")} }
  val specs=Models.catalog+files.filter { f->Models.catalog.none {it.file==f} }.map {ModelSpec(it,"Imported GGML model","Local")}
  itemsIndexed(specs,key={_,v->v.file}) {_,m ->
   val t=transfers[m.file];val installed=m.file in files
   Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
    Text(m.label,fontWeight=FontWeight.SemiBold);Text(m.file,style=MaterialTheme.typography.bodySmall);Text(m.size,style=MaterialTheme.typography.labelSmall)
    if(t?.busy==true) { if(t.progress>0) LinearProgressIndicator(progress={t.progress},modifier=Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth());Text(t.message,style=MaterialTheme.typography.bodySmall); TextButton(onClick={Models.cancel(m.file)}){Text("Cancel")} }
    else if(installed) Row { TextButton(enabled=!running,onClick={Sessions.update {it.copy(selectedModel=m.file)}}){Text(if(Sessions.state.collectAsStateWithLifecycle().value.selectedModel==m.file)"Selected" else "Use model")};TextButton(enabled=!running,onClick={delete=m.file}){Text("Delete")} }
    else { t?.message?.takeIf {it.isNotBlank()}?.let {Text(it,style=MaterialTheme.typography.bodySmall)};Button(onClick={Models.download(m)}){Text("Download")} }
   } }
  }
 }
 delete?.let {name->AlertDialog(onDismissRequest={delete=null},title={Text("Delete model?")},text={Text(name)},confirmButton={TextButton(onClick={Models.delete(name);delete=null}){Text("Delete")}},dismissButton={TextButton(onClick={delete=null}){Text("Cancel")}})}
}
