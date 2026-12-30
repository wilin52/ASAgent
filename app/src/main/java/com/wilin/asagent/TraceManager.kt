package com.wilin.asagent

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class TraceSpan(val step: Int, val stage: String, val durationUs: Long, val waiting: Boolean)
internal data class TaskTrace(
    val id: String, val startedAt: Long, val spans: List<TraceSpan> = emptyList(),
    val active: String? = null, val outcome: String? = null,
    val elapsedUs: Long = 0, val waitUs: Long = 0
)

/** Single active task. Only fixed labels and timing data are retained. */
internal class TraceManager {
    private val current = MutableStateFlow<List<TaskTrace>>(emptyList())
    val history = current.asStateFlow()
    private var begin = 0L
    private var since = 0L
    private var index = 1
    private var waiting = false

    fun start(id: String, stage: String, step: Int = 1) {
        finish("已替换")
        begin = SystemClock.elapsedRealtimeNanos()
        since = begin
        index = step
        waiting = false
        current.value = (listOf(TaskTrace(id, System.currentTimeMillis(), active = stage)) + current.value).take(40)
    }

    fun resume(id: String, stage: String, step: Int) {
        if (history.value.firstOrNull()?.active == null) start(id, stage, step)
        else enter(stage, step = step)
    }

    fun enter(stage: String, wait: Boolean = false, step: Int = index) {
        transition(stage, null)
        waiting = wait
        index = step
    }

    fun finish(outcome: String) = transition(null, outcome)

    private fun transition(next: String?, outcome: String?) {
        val history = current.value
        val task = history.firstOrNull() ?: return
        val stage = task.active ?: return
        val now = SystemClock.elapsedRealtimeNanos()
        val duration = (now - since) / 1000
        val span = TraceSpan(index, stage, duration, waiting)
        val updated = task.copy(spans = (task.spans + span).takeLast(128), active = next, outcome = outcome,
            elapsedUs = (now - begin) / 1000, waitUs = task.waitUs + if (waiting) duration else 0)
        current.value = listOf(updated) + history.drop(1)
        since = now
    }

    fun analyze(): TraceAnalysis = TraceAnalysis.of(history.value)

    fun clearCompleted() { current.value = current.value.filter { it.active != null } }
}
