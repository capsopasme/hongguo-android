package com.hongguo.android

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/** 定时关闭 choice as shown: "不开启", "30 分钟", and for the running one also what is left ("30 分钟 · 剩 12:05"). */
internal fun sleepTimerLabel(minutes: Int, remainingMs: Long? = null): String = when {
    minutes <= 0 -> "不开启"
    remainingMs == null -> "$minutes 分钟"
    else -> "$minutes 分钟 · 剩 ${sleepTimerRemainingText(remainingMs)}"
}

/** Rounded up, so the last second reads 0:01 rather than 0:00. */
internal fun sleepTimerRemainingText(remainingMs: Long): String {
    val totalSeconds = ((remainingMs.coerceAtLeast(0) + 999) / 1000)
    val hours = totalSeconds / 3600
    val minutes = totalSeconds % 3600 / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds) else "%d:%02d".format(minutes, seconds)
}

/** Time left on a timer ending at [endsAt] (elapsedRealtime; 0 for none). Ticks only while the caller is shown. */
@Composable
internal fun rememberSleepTimerRemaining(endsAt: Long): Long {
    var remaining by remember(endsAt) { mutableLongStateOf(if (endsAt > 0) endsAt - SystemClock.elapsedRealtime() else 0L) }
    LaunchedEffect(endsAt) {
        if (endsAt <= 0) return@LaunchedEffect
        while (true) {
            remaining = (endsAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            if (remaining <= 0) break
            delay(remaining % 1000 + 1)
        }
    }
    return remaining
}
