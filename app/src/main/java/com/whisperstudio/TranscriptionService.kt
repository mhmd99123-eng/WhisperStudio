package com.whisperstudio

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.*
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class TranscriptionService: Service() {
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val cancelled=AtomicBoolean(false)
 private var job: Job?=null
 private var wake: PowerManager.WakeLock?=null
 override fun onBind(intent: Intent?)=null
 override fun onCreate() {
  super.onCreate()
  getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("transcription","Transcription",NotificationManager.IMPORTANCE_LOW))
 }
 override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
  if(intent?.action=="cancel") { cancel(); return START_NOT_STICKY }
  if(job?.isActive==true) return START_NOT_STICKY
  val current=Sessions.state.value
  startForeground(1,notification("Preparing offline transcription",0),ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
  wake=(getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"WhisperStudio:transcribe").apply { acquire(6*60*60*1000L) }
  cancelled.set(false)
  Sessions.update { it.copy(running=true,cues=emptyList(),progress=0,status="Decoding source audio") }
  job=scope.launch {
   val pcm=File(cacheDir,"transcription.f32")
   try {
    val model=File(Models.directory,current.selectedModel)
    require(current.selectedModel.isNotBlank() && model.isFile) { "Select a downloaded or imported model first" }
    NativeEngine.reset()
    if(cancelled.get()) throw CancellationException()
    AudioDecoder.decode(this@TranscriptionService,Uri.parse(current.uri?:error("Select media first")),pcm,{ cancelled.get() }) { p -> report(p/5,"Decoding audio · $p%") }
    if(cancelled.get()) throw CancellationException()
    val o=current.options
    NativeEngine.transcribe(model.absolutePath,pcm.absolutePath,o.gpu,o.vad,o.sensitivity,o.boost,o.accurate,if(current.selectedModel.contains(".en")) "en" else o.language,object: NativeEngine.Callback {
     override fun onSegment(start: Long,end: Long,utf8: ByteArray) { if(!cancelled.get()) Sessions.add(Cue(startMs=start,endMs=end,text=utf8.toString(Charsets.UTF_8).trim())) }
     override fun onProgress(percent: Int,message: String) { report(20+percent*4/5,message) }
    })
    if(cancelled.get()) throw CancellationException()
    report(100,"Complete · ${Sessions.state.value.cues.size} cues ready to edit or export")
   } catch(e: CancellationException) { report(Sessions.state.value.progress,"Cancelled · completed cues saved") }
   catch(e: Throwable) { report(Sessions.state.value.progress,"Error: ${e.message?:e.javaClass.simpleName}") }
   finally {
    pcm.delete(); Sessions.update { it.copy(running=false) }; Sessions.save()
    if(wake?.isHeld==true) wake?.release(); wake=null
    stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
   }
  }
  return START_NOT_STICKY
 }
 private fun report(percent: Int,text: String) {
  val previous=Sessions.state.value
  if(previous.progress==percent && previous.status==text) return
  Sessions.update { it.copy(progress=percent,status=text) }
  if(Build.VERSION.SDK_INT<33 || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)==android.content.pm.PackageManager.PERMISSION_GRANTED) {
   getSystemService(NotificationManager::class.java).notify(1,notification(text,percent))
  }
 }
 private fun notification(text: String,progress: Int): Notification {
  val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
  val cancel=PendingIntent.getService(this,1,Intent(this,TranscriptionService::class.java).setAction("cancel"),PendingIntent.FLAG_IMMUTABLE)
  return NotificationCompat.Builder(this,"transcription").setSmallIcon(android.R.drawable.stat_sys_download).setContentTitle("WhisperStudio").setContentText(text).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setProgress(100,progress,false).addAction(0,"Cancel",cancel).build()
 }
 private fun cancel() { cancelled.set(true); runCatching { NativeEngine.cancel() } }
 override fun onTimeout(startId: Int,fgsType: Int) { cancel(); Sessions.update { it.copy(status="Android background time limit reached") }; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
 override fun onDestroy() { cancel(); scope.cancel(); if(wake?.isHeld==true) wake?.release(); wake=null; super.onDestroy() }
}
