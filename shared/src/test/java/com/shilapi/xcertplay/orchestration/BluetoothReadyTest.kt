package com.shilapi.xcertplay.orchestration

import android.bluetooth.BluetoothAdapter.*
import org.junit.Assert.assertEquals
import org.junit.Test

class BluetoothReadyTest {
    private fun waitMs(auto: Boolean, read: (Long) -> Int?): Long {
        var time = 0L
        awaitBluetoothReady(auto, { read(time) }, { time }, { time += it }, {})
        return time
    }

    @Test fun manualOffAndReadyNeverWait() {
        assertEquals(0L, waitMs(false) { STATE_OFF })
        assertEquals(0L, waitMs(true) { STATE_ON })
        assertEquals(0L, waitMs(true) { STATE_TURNING_OFF })
        assertEquals(100L, waitMs(false) { if (it == 0L) null else STATE_ON })
    }

    @Test fun automaticOffGraceAndSharedDeadline() {
        assertEquals(1000L, waitMs(true) { STATE_OFF })
        assertEquals(3000L, waitMs(true) { if (it < 900) STATE_OFF else STATE_TURNING_ON })
        assertEquals(600L, waitMs(false) { if (it < 600) STATE_TURNING_ON else STATE_ON })
        assertEquals(200L, waitMs(true) { if (it < 200) STATE_TURNING_ON else STATE_OFF })
    }
}
