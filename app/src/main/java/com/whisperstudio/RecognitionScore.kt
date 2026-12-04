package com.whisperstudio

import java.util.Locale

object RecognitionScore {
 data class Edits(val missing: Int=0, val added: Int=0, val changed: Int=0) {
  val total get()=missing+added+changed
 }
 private val separator=Regex("""[^\p{L}\p{M}\p{N}]+""")
 fun words(text: String)=separator.split(text.lowercase(Locale.ROOT)).filter { it.isNotEmpty() }
 /** Rolling rows retain individual edit counts. Ties prefer aligned substitutions. */
 fun <T> edits(reference: List<T>, actual: List<T>): Edits {
  var prev=Array(actual.size+1) { Edits(added=it) }
  var next=prev.copyOf()
  for((i,word) in reference.withIndex()) {
   next[0]=Edits(missing=i+1)
   for(j in actual.indices) {
    val sub=prev[j]
    val del=prev[j+1]
    val ins=next[j]
    next[j+1]=when {
     word==actual[j] -> sub
     sub.total<=del.total && sub.total<=ins.total -> sub.copy(changed=sub.changed+1)
     del.total<=ins.total -> del.copy(missing=del.missing+1)
     else -> ins.copy(added=ins.added+1)
    }
   }
   val tmp=prev;prev=next;next=tmp
  }
  return prev.last()
 }
 fun report(reference: String,actual: String): String {
  val r=words(reference);val h=words(actual)
  val w=edits(r,h)
  val rc=r.joinToString("").codePoints().toArray().toList()
  val hc=h.joinToString("").codePoints().toArray().toList()
  fun rate(errors: Int, units: Int)=if(units==0) "—" else String.format(Locale.US,"%.1f%%",100.0*errors/units)
  return "WER ${rate(w.total,r.size)} · CER ${rate(edits(rc,hc).total,rc.size)} · حذف ${w.missing} · إضافة ${w.added} · استبدال ${w.changed}"
 }
 data class Part(val label: String,val start: Long,val end: Long,val reference: String)
 data class Word(val start: Long,val end: Long,val text: String)
 fun suite(parts: List<Part>,output: List<Word>): String {
  val results=mutableListOf<String>()
  for(p in parts) {
   val take=output.filter { (it.start+it.end)/2 in p.start until p.end }
   val r=words(p.reference)
   val h=take.flatMap { words(it.text) }
   val edges=mutableListOf<Long>()
   if(r.isNotEmpty() && r.first()==h.firstOrNull()) edges+=kotlin.math.abs(take.first().start-p.start)
   if(r.isNotEmpty() && r.last()==h.lastOrNull()) edges+=kotlin.math.abs(take.last().end-p.end)
   val timing=if(edges.isEmpty()) "" else " · خطأ حدود متطابقة ${edges.average().toInt()} ms"
   results+=p.label+" · "+report(p.reference,h.joinToString(" "))+timing
  }
  return results.joinToString("\n")
 }
}
