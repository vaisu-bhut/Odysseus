package com.odysseus

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.odysseus.enforce.Enforcer
import com.odysseus.enforce.Report
import com.odysseus.policy.PolicyStore
import com.odysseus.state.OdysseusState
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Runs policy work off the main thread, one pass at a time. */
object Odysseus {
    private val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "odysseus-policy") }
    private val guard = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "odysseus-guard") }
    private val main = Handler(Looper.getMainLooper())
    private val backgroundQueued = AtomicBoolean(false)
    private val listeners = mutableSetOf<() -> Unit>()

    /** Screens that must react when a pass or a removal finishes (the home screen). Main thread only. */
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
            if (OdysseusState(app).locked) runCatching { Enforcer(app).guard(PolicyStore.get(app), pkg) }
        }
    }

    /** Testing only (debug mode, from adb): undoes everything without erasing the phone. */
    fun unlockAsync(context: Context) {
        val app = context.applicationContext
        worker.execute {
            Enforcer(app).unlockPhone(PolicyStore.get(app))
            OdysseusState(app).clear()
            notifyChanged()
        }
    }

    private fun applyNow(context: Context, reason: String): Report {
        val state = OdysseusState(context)
        val enforcer = Enforcer(context)
        val report = if (state.locked) {
            enforcer.applyAll(PolicyStore.get(context))
        } else {
            Report().also { it.warn("Odysseus", "Not locked", "Open Odysseus and tap Lock this phone.") }
        }
        state.saveReport(report, reason, enforcer.defaultsKey())
        return report
    }
}
