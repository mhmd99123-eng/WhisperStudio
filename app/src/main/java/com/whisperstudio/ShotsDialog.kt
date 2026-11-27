package com.whisperstudio

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/** Timing lines to the shot changes of video [uri]: analyse once (saved), show what would
 * move, apply as one undoable step. The analysis keeps going if the window is hidden. */
@Composable internal fun ShotsDialog(uri: String, s: StudioState, onClose: () -> Unit) {
 val context = LocalContext.current
 val p by ShotChanges.state.collectAsState()
 // Analysed before: the saved result at once.
 LaunchedEffect(uri) { if (!p.running && ShotChanges.saved(context, uri) != null) ShotChanges.start(context, uri) }
 val mine = p.uri == uri
 val running = mine && p.running
 val result = if (mine) p.result else null
 val plan = remember(result, s.cues) { result?.let { Readability.snapToShots(s.cues, it.cuts, it.frameMs, Readability.language(s.options)) } }
 val small = MaterialTheme.typography.bodySmall
 val muted = MaterialTheme.colorScheme.onSurfaceVariant
 fun close() { if (!running) ShotChanges.clear(); onClose() }
 AlertDialog(onDismissRequest = { close() }, title = { Text("ضبط التوقيت على تغيّر اللقطات") },
  text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
   when {
    running -> {
     Text("أحلل الفيديو… ${p.percent}%")
     LinearProgressIndicator(progress = { p.percent / 100f }, modifier = Modifier.fillMaxWidth())
     Text("تقدر تخفي النافذة، والتحليل يكمل.", style = small, color = muted)
    }
    mine && p.error.isNotEmpty() -> Text("ما قدرت أحلل الفيديو: ${p.error}")
    plan != null && result != null -> {
     Text("لقيت ${result.cuts.size} تغيّر لقطة.")
     if (plan.changes == 0) Text("التوقيت مضبوط عليها، ما يحتاج تغيير.")
     else {
      if (plan.starts > 0) Text("• ${plan.starts} سطر يبدأ مع اللقطة الجديدة، بدل ما يسبقها أو يتأخر عنها بلحظة")
      if (plan.ends > 0) Text("• ${plan.ends} سطر ينتهي قبل تغيّر اللقطة بإطارين، بدل ما يعبرها بلحظة")
      Text("الكلمات ما تتغير، والتوقيت فقط. تقدر تتراجع بـ ↶.", style = small, color = muted)
     }
    }
    else -> {
     Text("قاعدة نتفلكس: الترجمة اللي تبدأ أو تنتهي قريب من قطع المشهد تنضبط عليه، عشان ما تومض عند القطع.")
     Text("أحلل الفيديو مرة وحدة وأحفظ النتيجة. الفيديو الطويل ياخذ دقائق.", style = small, color = muted)
    }
   }
  } },
  confirmButton = {
   when {
    running -> TextButton(onClick = { ShotChanges.cancel() }) { Text("إيقاف") }
    plan != null && result != null && plan.changes > 0 -> TextButton(onClick = {
     val done = Sessions.snapToShots(result.cuts, result.frameMs)
     Toast.makeText(context, "انضبط ${done.changes} توقيت على اللقطات · ↶ للتراجع", Toast.LENGTH_SHORT).show()
     close()
    }) { Text("طبّق") }
    plan != null || (mine && p.error.isNotEmpty()) -> TextButton(onClick = { close() }) { Text("حسناً") }
    else -> TextButton(onClick = { ShotChanges.start(context, uri) }) { Text("حلّل") }
   }
  },
  dismissButton = {
   when {
    running -> TextButton(onClick = onClose) { Text("إخفاء") }
    plan != null && plan.changes > 0 -> TextButton(onClick = { close() }) { Text("إلغاء") }
    plan == null && !(mine && p.error.isNotEmpty()) -> TextButton(onClick = { close() }) { Text("إلغاء") }
    else -> {}
   }
  })
}
