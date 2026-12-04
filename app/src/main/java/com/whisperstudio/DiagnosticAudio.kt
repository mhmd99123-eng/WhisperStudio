package com.whisperstudio

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

object DiagnosticAudio {
 fun folder(context: Context) = File(context.cacheDir,"diagnostic").apply { mkdirs() }
 fun peaks(file: File): FloatArray {
  val peaks=FloatArray(100)
  RandomAccessFile(file,"r").use { reader ->
   reader.seek(44)
   val samples=(reader.length()-44)/4
   val block=ByteArray(8192)
   var index=0L
   while(index<samples) {
    val n=minOf(2048L,samples-index).toInt()
    reader.readFully(block,0,n*4)
    val values=ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    for(i in 0 until n) {
     val bin=((index+i)*100/samples).toInt()
     peaks[bin]=maxOf(peaks[bin],abs(values.get(i)))
    }
    index+=n
   }
  }
  return peaks
 }
}

@Composable internal fun DiagnosticPlayer() {
 val context=LocalContext.current
 val scope=rememberCoroutineScope()
 val files=remember { DiagnosticAudio.folder(context).listFiles()?.filter { it.extension=="wav" && it.length()>44 }?.sortedBy { it.name }.orEmpty() }
 if(files.isEmpty()) return
 var index by remember { mutableIntStateOf(0) }
 var menu by remember { mutableStateOf(false) }
 val file=files[index]
 val player=remember { ExoPlayer.Builder(context).build() }
 DisposableEffect(player) { onDispose { player.release() } }
 LaunchedEffect(file) { player.stop(); player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file))); player.prepare() }
 val peaks by produceState(FloatArray(0),file) { value=withContext(Dispatchers.IO) { DiagnosticAudio.peaks(file) } }
 val color=MaterialTheme.colorScheme.primary
 val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri ->
  if(uri!=null) scope.launch {
   val ok=withContext(Dispatchers.IO) { runCatching { file.inputStream().use { input -> requireNotNull(context.contentResolver.openOutputStream(uri)).use { input.copyTo(it) } } }.isSuccess }
   Toast.makeText(context,if(ok) "حُفظ ملف WAV" else "تعذّر حفظ الصوت",Toast.LENGTH_SHORT).show()
  }
 }
 Box {
  TextButton(onClick={menu=true}) { Text(file.nameWithoutExtension.substringAfter('_')+" ▾") }
  DropdownMenu(menu,{menu=false}) { files.forEachIndexed { i,f -> DropdownMenuItem(text={Text(f.nameWithoutExtension.substringAfter('_'))},onClick={index=i;menu=false}) } }
 }
 Canvas(Modifier.fillMaxWidth().height(40.dp)) { peaks.forEachIndexed { i,p ->
  val x=(i+0.5f)*size.width/peaks.size; val h=p.coerceIn(0f,1f)*size.height/2
  drawLine(color,Offset(x,size.height/2-h),Offset(x,size.height/2+h),2f)
 } }
 Row {
  TextButton(onClick={if(player.isPlaying) player.pause() else {player.seekTo(0);player.play()} }) { Text("تشغيل / إيقاف") }
  TextButton(onClick={export.launch("WhisperStudio-input-${index+1}.wav")}) { Text("تصدير WAV") }
 }
}
