package com.whisperstudio

import kotlinx.coroutines.flow.MutableStateFlow

/** Quick review: one doubtful line read again with a model the user picks, with a second of
 * context around it and any seconds the user added on either side. The answer waits in the
 * review card; nothing changes until the user takes it. */
object QuickAsk {
 /** [after]: the words heard, laid out like the line (null: nothing new, see [note]);
  * [start]/[end]: the line's times with what was heard in the added seconds; [times]: absolute
  * start and end of each heard word. */
 data class Ask(val cueId: String, val model: String, val running: Boolean = true, val before: String = "", val after: String? = null,
                val start: Long = 0, val end: Long = 0, val times: List<Long> = emptyList(), val note: String = "")
 val state = MutableStateFlow<Ask?>(null)
 /** Audio read on each side of the line for context only (its words are not taken). */
 const val CONTEXT_MS = 1_000L
}
