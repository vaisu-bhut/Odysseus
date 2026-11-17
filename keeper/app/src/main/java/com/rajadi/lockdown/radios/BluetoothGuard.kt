package com.rajadi.lockdown.radios

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import com.rajadi.lockdown.Keeper
import com.rajadi.lockdown.policy.BluetoothMode
import com.rajadi.lockdown.policy.PolicyStore
import com.rajadi.lockdown.state.KeeperState
import com.rajadi.lockdown.state.SafeDevice
import com.rajadi.lockdown.state.Window
import java.text.DateFormat
import java.util.Date

/**
 * The Bluetooth safe list. In "safe-list" mode only the devices paired during an Admin pairing
 * window may connect. Android gives apps no way to drop one connection or forget a pairing, so
 * when anything else connects or pairs, Keeper switches Bluetooth off (a device owner may) and
 * Admin says which device it was. Bluetooth stays off until it is turned back on from Admin.
 */
object BluetoothGuard {
    private fun adapter(ctx: Context): BluetoothAdapter? = ctx.getSystemService(BluetoothManager::class.java)?.adapter

    /** Keeper holds "Nearby devices", which it gives itself as device owner. Without it Bluetooth stays off. */
    fun canUse(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    fun hasRadio(ctx: Context): Boolean = adapter(ctx) != null

    /** Paired devices right now; null when Keeper cannot see them. */
    @SuppressLint("MissingPermission")
    fun paired(ctx: Context): List<SafeDevice>? {
        if (!canUse(ctx)) return null
        val adapter = adapter(ctx) ?: return emptyList()
        return runCatching { adapter.bondedDevices.orEmpty().map { SafeDevice(it.address, it.name ?: it.address) } }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    fun isOn(ctx: Context): Boolean = canUse(ctx) && runCatching { adapter(ctx)?.isEnabled == true }.getOrDefault(false)

    /** Device owners may still switch Bluetooth on and off (apps may not since Android 13). */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun switchOn(ctx: Context): Boolean = canUse(ctx) && runCatching { adapter(ctx)?.enable() == true }.getOrDefault(false)

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun switchOff(ctx: Context): Boolean = canUse(ctx) && runCatching { adapter(ctx)?.disable() == true }.getOrDefault(false)

    /** Called once from KeeperApp. Keeper is the home screen, so its process stays alive. */
    fun register(app: Context) {
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        // Exported on purpose: "connected" and "paired" come from the Bluetooth app (its own user
        // id), not from the core system, and a not-exported receiver would never hear them. All
        // three are protected broadcasts, so no other app can send them.
        app.registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = onEvent(context, intent)
            },
            filter,
            Context.RECEIVER_EXPORTED,
        )
    }

    private fun onEvent(context: Context, intent: Intent) {
        if (PolicyStore.get(context).radios.bluetooth != BluetoothMode.SAFE_LIST) return
        val state = KeeperState(context)
        if (!state.locked || state.isOpen(Window.PAIR_BLUETOOTH)) return
        if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
            if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR) != BluetoothAdapter.STATE_ON) return
            // Paired devices can only be read while Bluetooth is on, so this is the moment to check them.
            val safe = state.safeDevices
            if (safe == null || state.safeListPending) {
                Keeper.applyAsync(context, "Bluetooth on: making the safe list")
                return
            }
            paired(context)?.firstOrNull { !isSafe(safe, it.address) }?.let {
                block(context, state, "${it.name} (${it.address}) is paired but not on the safe list")
            }
            return
        }
        // A pairing window just closed and its pass has not run yet: that pass takes in what was paired.
        if (state.safeListPending) return
        val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
        val paired = intent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED
        if (paired && intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR) != BluetoothDevice.BOND_BONDED) return
        val safe = state.safeDevices ?: return // no list yet: the next pass makes one
        if (isSafe(safe, device.address)) return
        block(context, state, describe(context, device, if (paired) "paired" else "tried to connect"))
    }

    fun isSafe(safe: List<SafeDevice>, address: String?): Boolean =
        address != null && safe.any { it.address.equals(address, ignoreCase = true) }

    /** Switch Bluetooth off now and keep it off (the next pass adds the no_bluetooth restriction). */
    fun block(ctx: Context, state: KeeperState, why: String) {
        if (state.bluetoothBlocked.isEmpty()) state.bluetoothBlocked = why
        switchOff(ctx)
        Keeper.applyAsync(ctx, "Bluetooth switched off: $why")
    }

    @SuppressLint("MissingPermission")
    private fun describe(ctx: Context, device: BluetoothDevice, what: String): String {
        val name = if (canUse(ctx)) runCatching { device.name }.getOrNull() else null
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())
        return "${name ?: "An unnamed device"} (${device.address}) $what at $time"
    }
}
