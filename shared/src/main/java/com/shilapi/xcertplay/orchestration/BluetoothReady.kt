package com.shilapi.xcertplay.orchestration

import android.bluetooth.BluetoothAdapter

/** Worker thread only. OFF and TURNING_ON share one deadline; never enable a radio ourselves. */
internal fun awaitBluetoothReady(
    autoStart: Boolean,
    read: () -> Int?,
    now: () -> Long,
    sleep: (Long) -> Unit,
    log: (String) -> Unit,
) {
    val start = now()
    var last: String? = null
    var starting = false
    while (true) {
        val state = read()
        val elapsed = now() - start
        val name = when (state) {
            BluetoothAdapter.STATE_ON -> "ON"
            BluetoothAdapter.STATE_TURNING_ON -> "TURNING_ON"
            BluetoothAdapter.STATE_OFF -> "OFF"
            BluetoothAdapter.STATE_TURNING_OFF -> "TURNING_OFF"
            null -> "unavailable"
            else -> "unknown($state)"
        }
        val limit = when {
            state == BluetoothAdapter.STATE_TURNING_ON -> {
                starting = true
                3_000L
            }
            state == BluetoothAdapter.STATE_OFF && autoStart && !starting -> 1_000L
            state == null && last == null -> 100L
            else -> 0L
        }
        if (name != last || elapsed >= limit) log("Bluetooth readiness: state=$name elapsedMs=$elapsed auto=$autoStart")
        if (elapsed >= limit) return
        last = name
        sleep(minOf(100L, limit - elapsed))
    }
}
