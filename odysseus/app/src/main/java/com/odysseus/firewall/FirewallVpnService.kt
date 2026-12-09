package com.odysseus.firewall

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.odysseus.breaks.Breaks
import java.io.FileDescriptor

/**
 * The firewall, used only for internet breaks. Odysseus sets it as an always-on VPN that does
 * not block other apps, and its tunnel holds only the apps that must be offline right now: the app on a break
 * (or, while Odysseus has no usage access, every app that gets breaks). Their traffic comes here
 * and is dropped; every other app goes around the tunnel to the network as normal. Always-on starts
 * it at boot, and no other VPN can take its place.
 *
 * Every few seconds while the screen is on it asks [Breaks] which apps to cut off, and when that
 * changes it rebuilds the tunnel with those apps inside it.
 */
class FirewallVpnService : VpnService() {
    /** One tunnel: its interface, the thread that drains it, and the pipe that stops that thread. */
    private class Tunnel(val fd: ParcelFileDescriptor, val wakeRead: FileDescriptor, val wakeWrite: FileDescriptor, val drain: Thread) {
        fun stop() {
            try {
                Os.write(wakeWrite, byteArrayOf(1), 0, 1)
            } catch (e: ErrnoException) {
                // The drain thread has already stopped.
            }
            drain.join(500)
            listOf(wakeRead, wakeWrite).forEach { fd ->
                try {
                    Os.close(fd)
                } catch (e: ErrnoException) {
                    // Already closed.
                }
            }
            try {
                fd.close()
            } catch (e: Exception) {
                // Already closed.
            }
        }
    }

    private var tunnel: Tunnel? = null
    private var ticker: HandlerThread? = null
    private var handler: Handler? = null

    private val tick = object : Runnable {
        override fun run() {
            val changed = runCatching { Breaks.tick(this@FirewallVpnService) }.getOrDefault(false)
            if (changed) establish()
            val interactive = getSystemService(PowerManager::class.java)?.isInteractive ?: false
            // Quicker while a break runs, so coming back to that app finds it cut off within two seconds.
            if (interactive) handler?.postDelayed(this, if (Breaks.endsAt.isEmpty()) TICK_MS else BREAK_TICK_MS)
        }
    }

    /** Screen on: start ticking. Screen off: one last tick (nothing is on screen, so nothing is cut), then stop. */
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            handler?.removeCallbacks(tick)
            handler?.post(tick)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val thread = HandlerThread("odysseus-breaks").apply { start() }
        ticker = thread
        handler = Handler(thread.looper)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching { registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED) }
        handler?.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        establish()
        return START_STICKY
    }

    override fun onRevoke() {
        shutdown()
        super.onRevoke()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screen) }
        handler?.removeCallbacksAndMessages(null)
        ticker?.quitSafely()
        shutdown()
        super.onDestroy()
    }

    /**
     * Builds the tunnel around the apps to cut off now. Odysseus itself is always inside too (it has
     * no internet of its own): a tunnel with no app named would take every app's traffic. A new
     * tunnel takes over from the old one before the old one closes.
     */
    @Synchronized
    private fun establish() {
        val builder = Builder()
            .setSession("Odysseus breaks")
            .addAddress(V4_ADDRESS, 32)
            .addAddress(V6_ADDRESS, 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer(V4_DNS)
            .setBlocking(false)
        builder.addAllowedApplication(packageName)
        for (pkg in Breaks.cut - packageName) {
            try {
                builder.addAllowedApplication(pkg)
            } catch (e: PackageManager.NameNotFoundException) {
                // Uninstalled since the last pass.
            }
        }
        val fd = builder.establish() ?: return
        val pipe = Os.pipe()
        val drain = Thread({ drainLoop(fd.fileDescriptor, pipe[0]) }, "odysseus-firewall").apply {
            isDaemon = true
            start()
        }
        val old = tunnel
        tunnel = Tunnel(fd, pipe[0], pipe[1], drain)
        old?.stop()
    }

    /** Reads and discards packets. Sleeps in poll() until a packet or the stop signal arrives. */
    private fun drainLoop(tunFd: FileDescriptor, wake: FileDescriptor) {
        val buffer = ByteArray(32 * 1024)
        val fds = arrayOf(
            StructPollfd().apply {
                fd = tunFd
                events = OsConstants.POLLIN.toShort()
            },
            StructPollfd().apply {
                fd = wake
                events = OsConstants.POLLIN.toShort()
            },
        )
        val broken = OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL
        while (true) {
            try {
                Os.poll(fds, -1)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                return
            }
            if (fds[1].revents.toInt() != 0) return
            val events = fds[0].revents.toInt()
            if (events and broken != 0) return
            if (events and OsConstants.POLLIN != 0) {
                try {
                    Os.read(tunFd, buffer, 0, buffer.size)
                } catch (e: ErrnoException) {
                    if (e.errno != OsConstants.EAGAIN && e.errno != OsConstants.EINTR) return
                }
            }
        }
    }

    @Synchronized
    private fun shutdown() {
        tunnel?.stop()
        tunnel = null
    }

    companion object {
        private const val V4_ADDRESS = "10.111.222.1"
        private const val V6_ADDRESS = "fd00:111:222::1"
        private const val V4_DNS = "10.111.222.2"

        /** How often breaks are checked while the screen is on, and while one is running. */
        private const val TICK_MS = 5_000L
        private const val BREAK_TICK_MS = 2_000L

        /** Starts the service, or rebuilds its tunnel if it is running. */
        fun reload(context: Context) {
            try {
                context.startService(Intent(context, FirewallVpnService::class.java))
            } catch (e: Exception) {
                // Started from the background. Android restarts the always-on VPN itself.
            }
        }
    }
}
