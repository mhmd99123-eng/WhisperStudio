package com.whisperstudio

import java.util.Locale

/** Conservative, on-device text evidence for Parakeet, which returns no language posterior.
 * Function words vote only when distinctive across the supported languages. Abstain on
 * short text, proper names and matches shared by several languages. Never rewrites words. */
object AdaptiveLanguage {
 private val lexicon = mapOf(
  "en" to "the you your that with this have what from there they not was but are and",
  "fr" to "les des une pas vous avec pour dans est sont mais qui que cette",
  "es" to "los las una con para pero porque del como tengo está muy que",
  "de" to "der die das ich nicht ist und mit auf sind aber sie wir",
  "it" to "gli della sono che per non una questo anche come nella nel",
  "pt" to "não uma para com que dos são você mas isso pelo muito",
  "nl" to "het een van niet zijn voor met deze maar dat wordt",
  "da" to "jeg ikke det til som med også hvad har den kan hvor",
  "sv" to "jag inte det och att den med som också för vad från",
  "fi" to "että tämä mutta olen myös kuin niin on nyt sinun mitä",
  "et" to "see ning aga olen seda siis veel kõige mida kui tema",
  "el" to "και του την στο είναι δεν για που από αυτό της πως",
  "hu" to "hogy egy nem van meg csak igen ezt mint akkor vagy",
  "pl" to "się jest nie jak oraz przez dla ale tym ten już czy",
  "cs" to "jsem není jak ale že pro jsou také takhle tohle když",
  "sk" to "som nie ako ale pre keď tiež toto lebo sú ešte",
  "ro" to "este sunt pentru acest foarte care dar mai din această sau",
  "hr" to "sam nije što kako koji ali gdje zbog isto ovo već",
  "sl" to "sem niso kaj ampak tudi lahko ker tukaj kako zelo še",
  "bg" to "какво това съм със защото беше като няма този също дали",
  "ru" to "это что как для очень меня уже есть когда был нет потому",
  "uk" to "це що для дуже мене вже є коли був немає тому також",
  "lt" to "yra kad kaip bet labai čia kuris buvo taip net nes",
  "lv" to "tas kas ļoti arī viņš mēs šeit bija bet kāpēc tikai",
  "mt" to "għal huwa kienet ukoll iżda ħafna fejn dawn mhux hemm minn"
 )
 private val owners = lexicon.flatMap { (lang, words) -> words.split(' ').map { it to lang } }
  .groupBy({ it.first }, { it.second })
 private val word = Regex("""[\p{L}\p{M}]+""")
 fun detect(text: String): String {
  val tokens = word.findAll(text.lowercase(Locale.ROOT)).map { it.value }.toList()
  if (tokens.size < 3) return ""
  val votes = tokens.distinct().mapNotNull { owners[it]?.singleOrNull() }.groupingBy { it }.eachCount()
  val ranked = votes.entries.sortedByDescending { it.value }
  val top = ranked.firstOrNull() ?: return ""
  if (top.value < 2) return ""
  val second = ranked.getOrNull(1)?.value ?: 0
  return if (second >= 2 && top.value-second < 2) "mul" else if (top.value >= second+2) top.key else ""
 }
 fun summary(cues: List<Cue>): String? {
  val times = mutableMapOf<String, Long>()
  for (cue in cues) if (cue.lang.isNotBlank() && cue.lang != "mul") {
   times[cue.lang] = (times[cue.lang] ?: 0) + (cue.endMs - cue.startMs).coerceAtLeast(0)
  }
  val ranked = times.entries.sortedByDescending { it.value }
  return ranked.takeIf { it.isNotEmpty() }?.joinToString("، ", prefix="لغات المقاطع المصنّفة حسب مدتها · ") { it.key }
 }
}
