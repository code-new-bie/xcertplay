package com.shilapi.xcertplay

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class SessionLogFile(val file: File, private val maxBytes: Int = 30 * 1024 * 1024) : Closeable {
    init { require(maxBytes >= 2048) }
    private var headBytes = 0L
    private var rotations = 0
    private val tailSizes = ArrayDeque<Int>()
    private var tailBytes = 0L
    private val lock = Any()
    private val writerExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MAX_PENDING_LINES),
        { task -> Thread(task, "xcertplay-log-writer").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )
    private var output: BufferedOutputStream? = null
    private var bytesWritten = 0L
    private var closed = false
    private val lineFormatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun reset(header: String) {
        synchronized(lock) {
            if (closed) return
            file.parentFile?.mkdirs()
            output?.close()
            output = file.outputStream().buffered()
            bytesWritten = 0L
            headBytes = 0L
            rotations = 0
            tailSizes.clear()
            tailBytes = 0L
            writeLine(header)
        }
    }

    fun append(line: String) = enqueue { line }

    fun appendTimestamped(message: String, timestampMillis: Long) = enqueue {
        "${lineFormatter.format(Date(timestampMillis))}  $message"
    }

    private fun enqueue(line: () -> String) {
        synchronized(lock) {
            if (closed) return
            writerExecutor.execute {
                try {
                    writeLine(line())
                } catch (_: IOException) {
                    runCatching { output?.close() }
                    output = null
                }
            }
        }
    }

    private fun writeLine(line: String) {
        var bytes = line.toByteArray(StandardCharsets.UTF_8)
        val budget = maxBytes - maxBytes / 3 - 256
        if (bytes.size > budget) {
            val marker = "LOG TRUNCATED originalBytes=${bytes.size} ".toByteArray()
            var start = bytes.size - budget + marker.size
            while (start < bytes.size && bytes[start].toInt() and 0xc0 == 0x80) start++
            bytes = marker + bytes.copyOfRange(start, bytes.size)
        }
        val size = bytes.size + 1
        if (output == null) {
            java.io.RandomAccessFile(file, "rw").use { it.setLength(bytesWritten) }
            output = file.outputStreamForAppend()
        }
        if (bytesWritten + size > maxBytes) compactTail(size)
        val activeOutput = output ?: return
        activeOutput.write(bytes)
        activeOutput.write('\n'.code)
        activeOutput.flush()
        if (headBytes == bytesWritten && bytesWritten + size <= maxBytes / 3) {
            headBytes += size
        } else {
            tailSizes.addLast(size)
            tailBytes += size
        }
        bytesWritten += size
    }

    private fun File.outputStreamForAppend() = java.io.FileOutputStream(this, true).buffered()

    // As in upstream 1.4.2, keep complete records at both ends. Never load the whole log into RAM.
    private fun compactTail(incoming: Int) {
        val target = maxOf(maxBytes / 6L, headBytes + tailBytes + incoming + 128 - maxBytes)
        var dropped = 0L
        var count = 0
        while (dropped < target && count < tailSizes.size) dropped += tailSizes[count++]
        val marker = "LOG RETENTION rotations=${rotations + 1} droppedRecords=$count droppedBytes=$dropped\n".toByteArray()
        val temp = File.createTempFile("log-", ".rotate", file.absoluteFile.parentFile)
        try {
            output?.close()
            output = null
            file.inputStream().use { input ->
                temp.outputStream().buffered().use { dest ->
                    val buffer = ByteArray(64 * 1024)
                    var remaining = headBytes
                    while (remaining > 0) {
                        val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        if (n <= 0) throw IOException("Incomplete log header")
                        dest.write(buffer, 0, n)
                        remaining -= n
                    }
                    dest.write(marker)
                    input.channel.position(bytesWritten - tailBytes + dropped)
                    input.copyTo(dest, buffer.size)
                }
            }
            if (temp.length() != headBytes + marker.size + tailBytes - dropped) {
                throw IOException("Log rotation failed")
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            repeat(count) { tailSizes.removeFirst() }
            tailBytes -= dropped
            bytesWritten = headBytes + marker.size + tailBytes
            rotations++
            output = file.outputStreamForAppend()
        } finally {
            temp.delete()
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            writerExecutor.execute {
                runCatching { output?.close() }
                output = null
            }
            writerExecutor.shutdown()
        }
        writerExecutor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
    }

    private companion object {
        const val MAX_PENDING_LINES = 1024
    }
}
