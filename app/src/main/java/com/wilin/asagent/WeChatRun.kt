package com.wilin.asagent

import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** Activity and accessibility callbacks share the application main thread and process. */
internal class WeChatRun private constructor(val draft: AgentIntent.Draft?, private val deadline: Long) {
    var phase = 0
    var loggedPhase = -1
    var backCount = 0
    var lastBackAt = 0L
    var lastWindowLog = 0L

    companion object {
        private const val TTL_MS = 120_000L
        private val handler by lazy { Handler(Looper.getMainLooper()) }
        private val expiry = Runnable { clear() }
        private var active: WeChatRun? = null

        fun start(draft: AgentIntent.Draft?) {
            clear()
            active = WeChatRun(draft, SystemClock.elapsedRealtime() + TTL_MS)
            handler.postDelayed(expiry, TTL_MS)
        }

        fun current(): WeChatRun? {
            val run = active ?: return null
            if (SystemClock.elapsedRealtime() < run.deadline) return run
            clear()
            return null
        }

        fun clear() {
            if (active == null) return
            handler.removeCallbacks(expiry)
            active = null
        }
    }
}
