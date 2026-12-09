package com.rajadi.lockdown

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.rajadi.lockdown.enforce.Enforcer
import com.rajadi.lockdown.enforce.Report
import com.rajadi.lockdown.policy.PolicyStore
import com.rajadi.lockdown.receivers.WindowCloseReceiver
import com.rajadi.lockdown.state.KeeperState
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Runs policy work off the main thread, one pass at a time. */
object Keeper {
    private val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "keeper-policy") }
    private val guard = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "keeper-guard") }
    private val main = Handler(Looper.getMainLooper())
    private val backgroundQueued = AtomicBoolean(false)
    private val listeners = mutableSetOf<() -> Unit>()

    /** Screens that must react when a pass or a removal finishes (home screen, kiosk mode). Main thread only. */
    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }
    private fun notifyChanged() = main.post { listeners.toList().forEach { it() } }

    /**
     * Applies the policy. Background triggers (boot, package changes) pass no callback and are
     * merged, so a burst of package events causes one pass, not many.
     */
    fun applyAsync(context: Context, reason: String, onDone: ((Report) -> Unit)? = null) {
        val app = context.applicationContext
        val merge = onDone == null
        if (merge && !backgroundQueued.compareAndSet(false, true)) return
        worker.execute {
            if (merge) backgroundQueued.set(false)
            val report = applyNow(app, reason)
            if (onDone != null) main.post { onDone(report) }
            notifyChanged()
        }
    }

    /**
     * Checks a package the moment it is installed or updated, on its own thread so it never waits
     * behind a full pass: a blocked app is paused and removed within a second.
     */
    fun guardAsync(context: Context, pkg: String) {
        val app = context.applicationContext
        guard.execute {
            if (KeeperState(app).locked) runCatching { Enforcer(app).guard(PolicyStore.get(app), pkg) }
        }
    }

    fun removeAsync(context: Context, onDone: (Report) -> Unit) {
        val app = context.applicationContext
        worker.execute {
            val report = Enforcer(app).removeLockdown(PolicyStore.get(app))
            KeeperState(app).clear()
            main.post { onDone(report) }
            notifyChanged()
        }
    }

    private fun applyNow(context: Context, reason: String): Report {
        val state = KeeperState(context)
        val started = System.currentTimeMillis()
        val report = if (state.locked) {
            Enforcer(context).applyAll(PolicyStore.get(context), state)
        } else {
            Report().also { it.warn("Keeper", "Not locked", "Open Keeper and tap Lock this phone.") }
        }
        state.saveReport(report, reason)
        // Maintenance windows: forget the ones this pass closed, and wake up for the next one.
        state.forgetLapsedWindows(started)
        WindowCloseReceiver.schedule(context, state)
        return report
    }
}
