package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import com.shilapi.xcertplay.network.BluetoothHandoff
import com.shilapi.xcertplay.network.WifiScanPause
import java.util.concurrent.atomic.AtomicInteger

/** Why the CarPlay screen was opened, and whether one exists in this process. */
internal object CarPlayHostLaunch {
    const val EXTRA_SOURCE = "com.shilapi.xcertplay.extra.LAUNCH_SOURCE"
    const val SOURCE_BOOT = "boot auto-start"
    const val SOURCE_USB = "MFi USB adapter attached"
    const val SOURCE_IPHONE = "iPhone attached"

    private val hosts = AtomicInteger()

    /** A CarPlay screen exists, possibly in the background; it manages the CarPlay restrictions. */
    val hostRunning: Boolean get() = hosts.get() > 0

    private var initial: Pair<Boolean, Boolean>? = null

    fun hostCreated(context: Context? = null) {
        if (hosts.getAndIncrement() == 0) {
            initial = context?.let { BluetoothHandoff.hasLeftover(it) to WifiScanPause.hasLeftover(it) }
        }
    }

    fun restrictions(context: Context): String {
        fun origin(active: Boolean, before: Boolean?) = when {
            !active -> "none"
            before == true -> "present-at-host-start"
            before == false -> "after-host-start"
            else -> "unknown"
        }
        return "Bluetooth=${origin(BluetoothHandoff.hasLeftover(context), initial?.first)} " +
            "Wi-Fi=${origin(WifiScanPause.hasLeftover(context), initial?.second)}"
    }

    fun hostDestroyed() {
        hosts.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    fun source(intent: Intent?): String =
        intent?.getStringExtra(EXTRA_SOURCE) ?: when {
            intent?.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER) -> "app icon"
            else -> intent?.action ?: "unknown"
        }
}
