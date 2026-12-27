package com.whisperstudio

import android.app.Service
import android.content.*
import android.os.*
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Keep all LiteRT/QNN handles in :whisper_chip. A driver abort becomes a failed Binder
// call, so the original CPU graph can process the very same log-mel window.
private const val TOKEN="com.whisperstudio.WhisperWorker"
private const val LOAD=IBinder.FIRST_CALL_TRANSACTION
private const val ENCODE=LOAD+1
private const val CLOSE=LOAD+2
private const val SIZE=1500*1280
private const val INPUT=128*3000

class WhisperWorker: Service() {
 private var chip: WhisperChip?=null
 private val guard=Any()
 private fun releaseChip() { val old=chip;chip=null;old?.close() }
 private val endpoint=object:Binder(){
  override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean {
   if(code !in LOAD..CLOSE || reply==null) return super.onTransact(code,data,reply,flags)
   data.enforceInterface(TOKEN)
   check(Binder.getCallingUid()==android.os.Process.myUid())
   synchronized(guard) {
    try {
     when(code) {
      LOAD -> {
       releaseChip()
       val full=data.readInt()!=0
       CrashLog.beginChip(this@WhisperWorker,full)
       chip=WhisperChip.open(this@WhisperWorker,full)
      }
      ENCODE -> SharedMemory.CREATOR.createFromParcel(data).use { mem ->
       require(mem.size==SIZE*4)
       val buffer=mem.mapReadWrite()
       try {
        val floats=buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
        val input=FloatArray(INPUT)
        floats.get(input)
        val output=chip?.encode(input,3000) ?: error("فشل ترميز الصوت")
        require(output.size==SIZE)
        floats.rewind()
        floats.put(output)
       } finally { SharedMemory.unmap(buffer) }
      }
      CLOSE -> releaseChip()
     }
     reply.writeNoException()
     reply.writeString(null)
    } catch(e:Throwable) {
     reply.writeNoException()
     reply.writeString(e.javaClass.simpleName+" "+e.message.orEmpty().take(140))
    }
   }
   return true
  }
 }
 override fun onBind(intent:Intent):IBinder=endpoint
 override fun onDestroy(){ synchronized(guard){releaseChip()};super.onDestroy() }
}

internal class WhisperClient(private val c:Context,private val full:Boolean):AutoCloseable {
 private val latch=CountDownLatch(1)
 @Volatile private var remote:IBinder?=null
 private var bound=false
 private var failure:String?=null
 private var windows=0
 private var ms=0L
 private val connection=object:ServiceConnection {
  override fun onServiceConnected(name:ComponentName,service:IBinder) {remote=service;latch.countDown()}
  override fun onServiceDisconnected(name:ComponentName){ remote=null;latch.countDown() }
  override fun onBindingDied(name:ComponentName){remote=null;latch.countDown()}
  override fun onNullBinding(name:ComponentName){remote=null;latch.countDown()}
 }
 private fun transact(code:Int,mem:SharedMemory?=null){
  val service=remote ?: error("عملية الشريحة غير متصلة")
  val data=Parcel.obtain()
  val reply=Parcel.obtain()
  try {
   data.writeInterfaceToken(TOKEN)
   if(code==LOAD) data.writeInt(if(full) 1 else 0)
   mem?.writeToParcel(data,0)
   check(service.transact(code,data,reply,0))
   reply.readException()
   reply.readString()?.let { error(it) }
  }finally {data.recycle();reply.recycle()}
 }
 private fun fail(t:Throwable) {
  val phase=runCatching {java.io.File(c.filesDir,"whisper_chip_phase").readText().take(90)}.getOrDefault("")
  failure=phase+" · "+t.javaClass.simpleName+" "+t.message.orEmpty().take(120)
  WhisperChip.enable(c,false)
  close()
 }
 fun connect():WhisperClient {
  try {
   check(Looper.myLooper()!=Looper.getMainLooper())
   bound=c.bindService(Intent(c,WhisperWorker::class.java),connection,Context.BIND_AUTO_CREATE)
   check(bound && latch.await(12,TimeUnit.SECONDS))
   transact(LOAD)
  }catch(e:Exception){fail(e)}
  return this
 }
 @Suppress("unused") fun encode(features:FloatArray,length:Int):FloatArray? {
  if(failure!=null || length!=3000 || features.size!=INPUT) return null
  return try {
   val started=SystemClock.elapsedRealtime()
   SharedMemory.create("whisper-frame",SIZE*4).use { mem ->
    val bytes=mem.mapReadWrite()
    try {
     val floats=bytes.order(ByteOrder.nativeOrder()).asFloatBuffer()
     floats.put(features)
     transact(ENCODE,mem)
     floats.rewind()
     val output=FloatArray(SIZE)
     floats.get(output)
     windows++
     ms+=SystemClock.elapsedRealtime()-started
     output
    } finally { SharedMemory.unmap(bytes) }
   }
  }catch(e:Exception){fail(e);null}
 }
 fun report():String = when {
  failure!=null -> "توقف تسريع Whisper وعاد التفريغ للمعالج بعد $windows نافذة. $failure"
  windows==0 -> "لم تُستخدم شريحة Whisper في هذا التفريغ."
  else -> "Whisper NPU · $windows نافذة · متوسط ${ms/windows} ملّي ثانية مع نقل البيانات"
 }
 override fun close(){
  if(bound){
   bound=false
   if(failure==null) runCatching {transact(CLOSE)}
   runCatching { c.unbindService(connection) }
  }
  remote=null
  CrashLog.finishChip()
 }
}
