package com.rajadi.lockdown.firewall

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.FileDescriptor

/**
 * The firewall. Keeper sets this as an always-on VPN in lockdown mode, so Android sends every
 * app's traffic here and this service drops it. The internet apps are excluded from the tunnel
 * and also listed in the lockdown allowlist, so only their traffic reaches the real network.
 * If this service is not running, lockdown mode blocks everything except those apps.
 */
class FirewallVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var wakeRead: FileDescriptor? = null
    private var wakeWrite: FileDescriptor? = null
    private var drain: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        establish()
        return START_STICKY
    }

    override fun onRevoke() {
        shutdown()
        super.onRevoke()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    @Synchronized
    private fun establish() {
        shutdown()
        val builder = Builder()
            .setSession("Keeper firewall")
            .addAddress(V4_ADDRESS, 32)
            .addAddress(V6_ADDRESS, 128)
            .addRoute("0.0.0.0", 0)
            .addRoute("::", 0)
            .addDnsServer(V4_DNS)
            .setBlocking(false)
        for (pkg in FirewallConfig.load(this)) {
            try {
                builder.addDisallowedApplication(pkg)
            } catch (e: PackageManager.NameNotFoundException) {
                // Not installed yet. Keeper rebuilds the tunnel after installs.
            }
        }
        val fd = builder.establish() ?: return
        val pipe = Os.pipe()
        tun = fd
        wakeRead = pipe[0]
        wakeWrite = pipe[1]
        drain = Thread({ drainLoop(fd.fileDescriptor, pipe[0]) }, "keeper-firewall").apply {
            isDaemon = true
            start()
        }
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
        wakeWrite?.let { fd ->
            try {
                Os.write(fd, byteArrayOf(1), 0, 1)
            } catch (e: ErrnoException) {
                // The drain thread has already stopped.
            }
        }
        drain?.join(500)
        drain = null
        listOfNotNull(wakeRead, wakeWrite).forEach { fd ->
            try {
                Os.close(fd)
            } catch (e: ErrnoException) {
                // Already closed.
            }
        }
        wakeRead = null
        wakeWrite = null
        try {
            tun?.close()
        } catch (e: Exception) {
            // Already closed.
        }
        tun = null
    }

    companion object {
        private const val V4_ADDRESS = "10.111.222.1"
        private const val V6_ADDRESS = "fd00:111:222::1"
        private const val V4_DNS = "10.111.222.2"

        /** Rebuilds the tunnel with the current allowlist. */
        fun reload(context: Context) {
            try {
                context.startService(Intent(context, FirewallVpnService::class.java))
            } catch (e: Exception) {
                // Started from the background. Android restarts the always-on VPN itself.
            }
        }
    }
}
