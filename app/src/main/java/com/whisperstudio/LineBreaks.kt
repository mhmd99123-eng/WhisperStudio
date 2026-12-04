package com.whisperstudio

/** Where a two-line subtitle breaks, by the Netflix rules: the longer line at the bottom, no
 * one or two words alone on top, and (English) a break after punctuation or before a
 * conjunction or preposition, never between an article and its noun, a pronoun and its verb, an
 * auxiliary or negation and its verb, a preposition and what follows, or a first and last name.
 * Only the place of the line break changes, never a word or the timing. */
object LineBreaks {
 private val conjunctions = setOf("and", "but", "or", "nor", "so", "yet", "because", "although", "though", "while", "if", "when", "whether",
  "unless", "until", "since", "than", "that", "which", "who", "whom", "whose", "where", "whereas")
 private val prepositions = setOf("of", "to", "in", "on", "at", "for", "with", "from", "by", "about", "into", "onto", "over", "under", "between",
  "through", "without", "against", "during", "around", "across", "like", "upon", "within", "toward", "towards", "behind", "beyond", "near",
  "after", "before", "among", "along", "past", "inside", "outside", "despite")
 private val determiners = setOf("a", "an", "the", "my", "your", "his", "her", "its", "our", "their", "this", "these", "those", "some", "any",
  "every", "each", "no", "another")
 private val pronouns = setOf("i", "you", "he", "she", "we", "they", "it")
 private val auxiliaries = setOf("am", "is", "are", "was", "were", "be", "been", "being", "have", "has", "had", "do", "does", "did", "will", "would",
  "can", "could", "shall", "should", "may", "might", "must", "not", "i'm", "you're", "he's", "she's", "it's", "we're", "they're", "i've",
  "you've", "we've", "they've", "i'll", "you'll", "he'll", "she'll", "we'll", "they'll", "i'd", "you'd", "he'd", "she'd", "we'd", "they'd")
 private val sentenceEnd = Regex("[.!?…]$")
 private val clauseEnd = Regex("[.,!?:;،؛؟…]$")

 private fun bare(word: String) = word.lowercase().replace('’', '\'').trim { !it.isLetter() && it != '\'' }
 private fun capitalised(word: String) = word.firstOrNull { it.isLetter() }?.isUpperCase() == true && bare(word) != "i"

 /** Extra cost of ending the top line after words[k] ([left] / [right]: letters of each line). */
 fun cost(words: List<String>, k: Int, left: Int, right: Int, lang: String): Double {
  var cost = 0.0
  // A bottom-heavy pyramid: a longer top line costs a little more.
  if (left > right) cost += (left - right) * 0.5
  // Two words alone on top (one word is already penalised by the layout).
  if (k == 1) cost += 10.0
  val english = lang.isEmpty() || lang.lowercase().startsWith("en")
  if (!english || clauseEnd.containsMatchIn(words[k])) return cost
  val a = bare(words[k]); val b = bare(words[k + 1])
  when {
   b in conjunctions -> cost -= 8.0
   b in prepositions -> cost -= 5.0
  }
  if (a in determiners) cost += 30.0
  if (a in pronouns) cost += 20.0
  if (a in auxiliaries || a.endsWith("n't") || b == "not" || b.endsWith("n't")) cost += 15.0
  if (a in prepositions) cost += 12.0
  // Two capitalised words mid-sentence: most likely a name.
  val sentenceStart = k == 0 || sentenceEnd.containsMatchIn(words[k - 1])
  if (!sentenceStart && capitalised(words[k]) && capitalised(words[k + 1])) cost += 20.0
  return cost
 }

 /** A two-line [text] with its break moved to the best place by the rules (it stays the same
  * when that is already the best); one line, or more than two, stays as it is. */
 fun rebreak(text: String, maxChars: Int, lang: String): String {
  val lines = text.trim().split('\n')
  if (lines.size != 2 || maxChars <= 0) return text
  val words = Speakers.words(text)
  // Two lines that would fit on one were broken on purpose (by hand, or two voices): keep them.
  if (words.size < 2 || words.joinToString(" ").let { it.codePointCount(0, it.length) } <= maxChars) return text
  return Srt.twoLines(words, maxChars, rules = true, lang = lang)
 }
}
