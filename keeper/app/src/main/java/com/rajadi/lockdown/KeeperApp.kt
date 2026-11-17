package com.rajadi.lockdown

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter

class KeeperApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Keeper is the home screen, so its process is almost always alive. Any app that
        // appears (a system update, an install while installs were allowed) is checked
        // against the policy straight away. Boot and opening Keeper's home also re-check.
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        registerReceiver(
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    Keeper.applyAsync(context, "package change: " + (intent.data?.schemeSpecificPart ?: "unknown"))
                }
            },
            filter,
            Context.RECEIVER_NOT_EXPORTED,
        )
    }
}
