package com.whisperstudio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.*

/** Disk-backed absolute media timeline. Never concatenates speech across gaps. */
object AudioDecoder {
 fun decode(context: Context, uri: Uri, output: File, cancelled: ()->Boolean, progress: (Int)->Unit) {
  val extractor=MediaExtractor()
  var decoder: MediaCodec?=null
  try {
   extractor.setDataSource(context,uri,null)
   val track=(0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true } ?: error("Selected file has no supported audio track")
   extractor.selectTrack(track)
   val inputFormat=extractor.getTrackFormat(track)
   val duration=if(inputFormat.containsKey(MediaFormat.KEY_DURATION)) inputFormat.getLong(MediaFormat.KEY_DURATION) else 0L
   decoder=MediaCodec.createDecoderByType(inputFormat.getString(MediaFormat.KEY_MIME)!!)
   inputFormat.setInteger(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_FLOAT)
   decoder.configure(inputFormat,null,null,0); decoder.start()
   val codec=decoder
   var rate=inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
   var channels=inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
   var encoding=AudioFormat.ENCODING_PCM_16BIT
   var inputEnded=false; var outputEnded=false
   var expectedFrame: Long?=null
   val info=MediaCodec.BufferInfo()
   RandomAccessFile(output,"rw").use { file ->
    file.setLength(0)
    val pending=ByteBuffer.allocate(64*1024).order(ByteOrder.LITTLE_ENDIAN)
    var pendingStart=0L
    fun flush() {
     if(pending.position()>0) { file.seek(pendingStart); file.write(pending.array(),0,pending.position()); pending.clear() }
    }
    fun writeAt(sample: Long, value: Float) {
     if(sample<0) return
     val position=sample*4
     // Sparse gaps read as zero; hard cap catches broken container timestamps.
     require(position < 64L*1024*1024*1024) { "Invalid media timestamp" }
     if(pending.position()>0 && pendingStart+pending.position()!=position) flush()
     if(pending.remaining()<4) flush()
     if(pending.position()==0) pendingStart=position
     pending.putFloat(value.coerceIn(-1f,1f))
    }
    var resampler=TimelineResampler(rate) { sample,value -> writeAt(sample,value) }
    while(!outputEnded) {
     if(cancelled()) throw CancellationException("Cancelled")
     if(!inputEnded) {
      val i=codec.dequeueInputBuffer(10000)
      if(i>=0) {
       val buffer=codec.getInputBuffer(i)!!
       val size=extractor.readSampleData(buffer,0)
       if(size<0) { codec.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputEnded=true }
       else { codec.queueInputBuffer(i,0,size,extractor.sampleTime,0); extractor.advance() }
      }
     }
     when(val i=codec.dequeueOutputBuffer(info,10000)) {
      MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
       val format=codec.outputFormat
       rate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
       encoding=if(format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
       require(encoding in listOf(AudioFormat.ENCODING_PCM_FLOAT,AudioFormat.ENCODING_PCM_16BIT)) { "Unsupported decoder PCM encoding: $encoding" }
       resampler.finish()
       resampler=TimelineResampler(rate) { sample,value -> writeAt(sample,value) }
       expectedFrame=null
      }
      else -> if(i>=0) {
       try {
        if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
         val bytes=codec.getOutputBuffer(i)!!.duplicate().order(ByteOrder.LITTLE_ENDIAN)
         bytes.position(info.offset); bytes.limit(info.offset+info.size)
         val frames=info.size / (channels * if(encoding==AudioFormat.ENCODING_PCM_FLOAT) 4 else 2)
         val ptsFrame=(info.presentationTimeUs*rate/1_000_000.0).roundToLong()
         // PTS rounding can be +/- 1 frame. Larger gaps reset interpolation and
         // remain zeros on the media timeline, rather than shifting later speech.
         val first=expectedFrame?.takeIf { abs(it-ptsFrame)<=2 } ?: ptsFrame
         for(frame in 0 until frames) {
          var mono=0f
          repeat(channels) { mono+=if(encoding==AudioFormat.ENCODING_PCM_FLOAT) bytes.float else bytes.short/32768f }
          mono=(mono/channels).let { if(it.isFinite()) it else 0f }
          resampler.push(first+frame,mono)
         }
         expectedFrame=first+frames
         if(duration>0) progress((info.presentationTimeUs*100/duration).toInt().coerceIn(0,99))
        }
        outputEnded=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
       } finally { codec.releaseOutputBuffer(i,false) }
      }
     }
    }
    resampler.finish()
    flush()
    require(file.length()>0) { "Decoder produced no audio" }
   }
  } finally { runCatching { decoder?.stop() }; decoder?.release(); extractor.release() }
 }
}
