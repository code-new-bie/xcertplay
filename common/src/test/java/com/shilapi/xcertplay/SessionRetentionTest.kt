package com.shilapi.xcertplay

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionRetentionTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun multipleRotationsKeepCompleteHeadAndNewestRecords() {
        val file = folder.newFile()
        SessionLogFile(file, 3072).use { log ->
            log.reset("start")
            repeat(200) { log.append("$it 中文".repeat(10)) }
            log.append("终".repeat(4000))
            log.append("last")
        }
        val text = file.readText()
        assertTrue(file.length() <= 3072)
        assertTrue(text.startsWith("start\n0 中文"))
        assertTrue(text.endsWith("终\nlast\n"))
        assertTrue("LOG RETENTION" in text && "LOG TRUNCATED" in text && '\uFFFD' !in text)
    }
}
