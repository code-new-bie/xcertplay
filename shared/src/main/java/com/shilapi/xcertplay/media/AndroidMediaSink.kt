package com.shilapi.xcertplay.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import com.shilapi.xcertplay.airplay.AudioStreamId
import com.shilapi.xcertplay.airplay.MediaSink
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.VideoAccessUnit
import com.shilapi.xcertplay.airplay.VideoCodec
import com.shilapi.xcertplay.airplay.toHexString
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** The main screen's stream type; the instrument cluster's is 111. */
private const val MAIN_SCREEN_TYPE = 110

/**
 * Android rendering backend for the CarPlay media engine. Video frames are
 * decoded with MediaCodec onto a Surface; audio streams are decoded to PCM and
 * played through AudioTrack. Call [close] when the session tears down.
 */
class AndroidMediaSink(
    private val context: Context,
    surface: Surface? = null,
    private val videoWidth: Int = 1280,
    private val videoHeight: Int = 720,
    private val preferSoftwareHevcDecoder: Boolean = false,
    private val advancedAudioChannelMapping: Boolean = false,
    private val mainMediaAudioBufferDurationMs: Int = MainMediaAudioBuffer.DEFAULT_DURATION_MS,
    /** Start-up buffer of navigation prompts ([NavigationAudioBuffer]). */
    private val navigationAudioBufferDurationMs: Int = NavigationAudioBuffer.DEFAULT_DURATION_MS,
    private val microphoneGainPercent: Int = MicrophoneGain.DEFAULT_PERCENT,
    mediaMetricsMonitor: MediaMetricsMonitor? = null,
    onScreenStreamActiveChanged: ((Int, Boolean) -> Unit)? = null,
    /** Head-unit legacy stream numbers ([VehicleAudioChannel]); 0 keeps usage routing. */
    private val mediaChannel: Int = VehicleAudioChannel.AUTOMATIC,
    private val navigationChannel: Int = VehicleAudioChannel.AUTOMATIC,
    /** Head-unit stream number for CarPlay calls; 0 keeps usage routing. */
    private val phoneChannel: Int = VehicleAudioChannel.AUTOMATIC,
    /** Written to the session log: audio routes and microphone sources. */
    private val diagnostic: (String) -> Unit = {},
) : MediaSink {
    private val defaultSurface = surface
    @Volatile private var screenStreamActiveChanged = onScreenStreamActiveChanged
    private val surfaces = ConcurrentHashMap<Int, Surface>()
    private val videoDecoders = ConcurrentHashMap<Int, VideoDecoder>()
    private val audioRenderers = ConcurrentHashMap<AudioStreamId, AudioRenderer>()
    private val microphoneUplinks = ConcurrentHashMap<AudioStreamId, MicrophoneUplink>()
    private val videoRecoveryHandlers = ConcurrentHashMap<Int, () -> Boolean>()
    private val pendingVideoCodec = ConcurrentHashMap<Int, VideoCodec>()
    private val activeScreenTypes = mutableSetOf<Int>()
    private val videoGaps = ConcurrentHashMap<Int, ArrivalGapDetector>()
    private val callStreams = ConcurrentHashMap<AudioStreamId, CallStreamStats>()
    private val callLogLock = Any()
    private val callLogger = ScheduledThreadPoolExecutor(1) {
        Thread(it, "xcertplay-call-diagnostics").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var callLogTask: ScheduledFuture<*>? = null

    /** Packets of a call or Siri stream, logged when it ends to show whether audio really flowed. */
    private class CallStreamStats(val startedMs: Long) {
        val received = AtomicLong()
        val lastReceivedMs = AtomicLong(-1)
    }
    @Volatile private var mediaMetricsMonitor = mediaMetricsMonitor

    fun setSurface(type: Int, surface: Surface) {
        surfaces[type] = surface
        videoDecoders[type]?.setSurface(surface)
    }

    fun clearSurface(type: Int, surface: Surface) {
        if (surfaces.remove(type, surface)) videoDecoders[type]?.setSurface(null)
    }

    /**
     * A host that adopts a running session attaches after its screen streams started, so the
     * streams already active are replayed to the new listener.
     */
    fun setScreenStreamActiveChangedListener(listener: ((Int, Boolean) -> Unit)?) {
        val active = synchronized(activeScreenTypes) {
            screenStreamActiveChanged = listener
            activeScreenTypes.toList()
        }
        if (listener != null) active.forEach { listener(it, true) }
    }

    fun setMediaMetricsMonitor(monitor: MediaMetricsMonitor?) {
        mediaMetricsMonitor = monitor
        videoDecoders.values.forEach { it.setMediaMetricsMonitor(monitor) }
        audioRenderers.values.forEach { it.setMediaMetricsMonitor(monitor) }
    }

    override fun onVideoRecoveryHandler(type: Int, requestKeyFrame: (() -> Boolean)?) {
        if (requestKeyFrame == null) videoRecoveryHandlers.remove(type)
        else videoRecoveryHandlers[type] = requestKeyFrame
    }

    override fun onVideoCodec(type: Int, codec: VideoCodec) {
        pendingVideoCodec[type] = codec
    }

    override fun onVideoConfig(type: Int, codecData: ByteArray) {
        val codec = pendingVideoCodec[type] ?: VideoCodec.H264
        videoDecoder(type).configure(codec, codecData)
    }

    override fun onVideoFrame(type: Int, accessUnit: VideoAccessUnit) {
        val arrivalUs = System.nanoTime() / 1_000L
        val arrivalMs = arrivalUs / 1_000L
        // A static screen, the call screen included, refreshes about once a second; only a pause in
        // a moving picture counts as a stall.
        val decoder = videoDecoder(type)
        videoGaps.computeIfAbsent(type) { ArrivalGapDetector.video() }
            .onArrival(arrivalMs)
            ?.let {
                reportStall("video type=$type", it)
                report("Video stages type=$type ${decoder.stages(arrivalMs, accessUnit.receivedNs)}")
            }
        decoder.lastReadNs = accessUnit.receivedNs
        decoder.submit(accessUnit, arrivalUs)
    }

    override fun onScreenStreamActive(type: Int, active: Boolean) {
        synchronized(activeScreenTypes) {
            if (active) activeScreenTypes.add(type) else activeScreenTypes.remove(type)
        }
        videoGaps.remove(type)
        if (!active) {
            videoDecoders.remove(type)?.close()
            pendingVideoCodec.remove(type)
            videoRecoveryHandlers.remove(type)
        }
        screenStreamActiveChanged?.invoke(type, active)
    }

    override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
        when (channelOf(id)) {
            AudioChannel.MEDIA -> CarPlayAudioFocus.onMediaStarted(context, diagnostic)
            AudioChannel.PHONE -> CarPlayAudioFocus.onCallStarted(context, diagnostic)
            else -> Unit
        }
        if (channelOf(id) == AudioChannel.PHONE || channelOf(id) == AudioChannel.ASSISTANT) {
            callStreams[id] = CallStreamStats(SystemClock.elapsedRealtime())
            synchronized(callLogLock) {
                if (callLogTask == null && !callLogger.isShutdown) {
                    callLogTask = callLogger.scheduleWithFixedDelay(::logCallTraffic, 5, 5, TimeUnit.SECONDS)
                }
            }
        }
        audioRenderer(id, format).start()
    }

    private fun channelOf(id: AudioStreamId): AudioChannel = AudioChannelMapper.map(
        id.audioType,
        id.type,
        if (advancedAudioChannelMapping) AudioChannelMappingMode.AUTOMOTIVE_BUS
        else AudioChannelMappingMode.MOBILE_COMPATIBLE,
    ).channel

    override fun onAudioRtp(id: AudioStreamId, format: AudioFormat, rtp: ByteArray, sample: Int) {
        callStreams[id]?.let {
            val now = SystemClock.elapsedRealtime()
            it.lastReceivedMs.set(now)
            if (it.received.incrementAndGet() == 1L) {
                report("Call audio first packet type=${id.type} audioType=${id.audioType} elapsedMs=$now")
            }
        }
        audioRenderer(id, format).submit(rtp, sample)
    }

    override fun onAudioStopped(id: AudioStreamId) {
        if (channelOf(id) == AudioChannel.PHONE) CarPlayAudioFocus.onCallStopped()
        callStreams.remove(id)?.let { stats ->
            val now = SystemClock.elapsedRealtime()
            val seconds = (now - stats.startedMs) / 1000.0
            report(
                "Call audio stream ended type=${id.type} audioType=${id.audioType} after " +
                    "${"%.1f".format(seconds)}s: received ${stats.received.get()} packets " +
                    "elapsedMs=$now lastDownGapMs=${stats.lastReceivedMs.get().takeIf { it >= 0 }?.let { now - it } ?: "none"}",
            )
        }
        audioRenderers.remove(id)?.let { renderer ->
            // The iPhone tears a prompt down as soon as it has sent it; let the buffered end play.
            if (NavigationAudioBuffer.isPromptStream(id.type)) {
                renderer.finish(NavigationAudioBuffer.drainLimitMs(navigationAudioBufferDurationMs))
            } else {
                renderer.close()
            }
        }
        synchronized(callLogLock) {
            if (callStreams.isEmpty()) { callLogTask?.cancel(false); callLogTask = null }
        }
    }

    override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
        val uplink = microphoneUplinks.computeIfAbsent(id) {
            MicrophoneUplink(context, config, microphoneGainPercent, diagnostic)
        }
        val started = uplink.start()
        if (!started) microphoneUplinks.remove(id, uplink)
        report("Microphone uplink start type=${id.type} audioType=${id.audioType} started=$started " +
            "elapsedMs=${SystemClock.elapsedRealtime()} codec=${config.codec} rate=${config.sampleRate}")
    }

    override fun onMicrophoneStopped(id: AudioStreamId) {
        microphoneUplinks.remove(id)?.let { uplink ->
            uplink.close()
            val now = SystemClock.elapsedRealtime()
            report("Microphone uplink ended type=${id.type} audioType=${id.audioType}: sent ${uplink.sentPackets.get()} packets " +
                "elapsedMs=$now lastUpGapMs=${uplink.lastSentMs.get().takeIf { it >= 0 }?.let { now - it } ?: "none"}")
        }
    }

    fun close() {
        callLogger.shutdownNow()
        callStreams.keys.toList().forEach(::onAudioStopped)
        videoDecoders.values.forEach(VideoDecoder::close)
        videoDecoders.clear()
        videoRecoveryHandlers.clear()
        pendingVideoCodec.clear()
        audioRenderers.values.forEach(AudioRenderer::close)
        audioRenderers.clear()
        microphoneUplinks.values.forEach(MicrophoneUplink::close)
        microphoneUplinks.clear()
        CarPlayAudioFocus.releaseAll()
    }

    private fun videoDecoder(type: Int): VideoDecoder =
        videoDecoders.computeIfAbsent(type) {
            VideoDecoder(
                // Only the main screen may fall back to the default Surface: the cluster's stream
                // waits for its own instead of drawing over CarPlay.
                surfaces[type] ?: defaultSurface.takeIf { type == MAIN_SCREEN_TYPE },
                videoWidth,
                videoHeight,
                preferSoftwareHevcDecoder,
                mediaMetricsMonitor,
                requestKeyFrame = { videoRecoveryHandlers[type]?.invoke() ?: false },
            )
        }

    private fun report(message: String) {
        Log.i("xcertplay-usb", message)
        runCatching { diagnostic(message) }
    }

    private fun logCallTraffic() {
        val now = SystemClock.elapsedRealtime()
        callStreams.forEach { (id, stats) ->
            val uplink = microphoneUplinks[id]
            report("Call audio traffic type=${id.type} audioType=${id.audioType} elapsedMs=$now " +
                "ageMs=${now - stats.startedMs} downPackets=${stats.received.get()} " +
                "upPackets=${uplink?.sentPackets?.get() ?: 0} microphoneActive=${uplink != null} " +
                "lastDownGapMs=${stats.lastReceivedMs.get().takeIf { it >= 0 }?.let { now - it } ?: "none"} " +
                "lastUpGapMs=${uplink?.lastSentMs?.get()?.takeIf { it >= 0 }?.let { now - it } ?: "none"}")
        }
    }

    /** The log line's time is when packets resumed; the stall began [gapMs] earlier. */
    private fun reportStall(stream: String, gapMs: Long) {
        val now = SystemClock.elapsedRealtime()
        val message = "Media stall $stream: no packets for ${gapMs}ms elapsedMs=$now gapStartMs=${now - gapMs}"
        Log.w("xcertplay-usb", message)
        runCatching { diagnostic(message) }
    }

    @Synchronized
    private fun audioRenderer(id: AudioStreamId, format: AudioFormat): AudioRenderer {
        val existing = audioRenderers[id]
        if (existing?.format == format) return existing
        existing?.close()
        return AudioRenderer(
            format,
            advancedAudioChannelMapping,
            mainMediaAudioBufferDurationMs,
            navigationAudioBufferDurationMs,
            mediaMetricsMonitor,
            mediaChannel,
            navigationChannel,
            phoneChannel,
            diagnostic,
        ).also {
            audioRenderers[id] = it
        }
    }
}

private sealed interface VideoJob {
    data class Config(val codec: VideoCodec, val codecData: ByteArray) : VideoJob
    data class Frame(val accessUnit: VideoAccessUnit, val receivedUs: Long) : VideoJob
}

/** Serial MediaCodec video decoder: one worker owns configure and frame feeding. */
private class VideoDecoder(
    surface: Surface?,
    private val width: Int,
    private val height: Int,
    private val preferSoftwareHevcDecoder: Boolean,
    mediaMetricsMonitor: MediaMetricsMonitor?,
    private val requestKeyFrame: () -> Boolean,
) : Closeable {
    private val queue = VideoWorkQueue<VideoJob>(8) { job -> if (job is VideoJob.Frame) job.accessUnit.close() }
    @Volatile private var running = true
    @Volatile private var decoder: MediaCodec? = null
    private var pump: VideoDecodePump? = null
    private var syncGate: VideoSyncGate? = null
    private var pendingSinceNs = 0L
    private var lastPtsUs = 0L
    private var statsStartNs = System.nanoTime()
    private var inputCount = 0
    private var outputCount = 0
    private var inputRetries = 0
    private var syncSkips = 0
    private var maxOutputAgeUs = 0L
    private var needsKeyFrame = false
    private var lastKeyFrameRequestNs = 0L
    @Volatile private var requestedSurface: Surface? = surface
    var lastReadNs = 0L
    @Volatile private var lastInputNs = 0L
    @Volatile private var lastOutputNs = 0L
    @Volatile private var lastRenderRequestNs = 0L

    fun stages(nowMs: Long, readNs: Long): String {
        fun age(ns: Long) = if (ns == 0L) -1L else nowMs - ns / 1_000_000L
        val gap = if (lastReadNs == 0L || readNs == 0L) -1L else (readNs - lastReadNs) / 1_000_000L
        return "readGapMs=$gap decryptAndConvertMs=${age(readNs)} inputAgeMs=${age(lastInputNs)} " +
            "outputAgeMs=${age(lastOutputNs)} renderRequestAgeMs=${age(lastRenderRequestNs)} " +
            "surfaceValid=${requestedSurface?.isValid == true}"
    }
    private var outputSurface: Surface? = surface
    private var heldFrame: VideoJob.Frame? = null
    private var lastConfig: VideoJob.Config? = null
    // Drained every few milliseconds; one is reused rather than allocated each time.
    private val drainInfo = MediaCodec.BufferInfo()
    private var renderedFrameLogged = false
    private var submittedFrameLogged = false
    private var duplicateConfigLogged = false
    private var awaitingConfigLogged = false
    @Volatile private var mediaMetricsMonitor = mediaMetricsMonitor
    private val thread = Thread(::run, "carplay-video").apply { isDaemon = true; start() }

    fun configure(codec: VideoCodec, codecData: ByteArray) {
        queue.control(VideoJob.Config(codec, codecData.copyOf()))
    }

    fun submit(accessUnit: VideoAccessUnit, arrivalUs: Long) {
        if (!queue.frame(VideoJob.Frame(accessUnit, arrivalUs))) accessUnit.close()
    }

    fun setSurface(surface: Surface?) {
        requestedSurface = surface
    }

    fun setMediaMetricsMonitor(monitor: MediaMetricsMonitor?) {
        mediaMetricsMonitor = monitor
    }

    override fun close() {
        running = false
        queue.close()
        thread.interrupt()
    }

    private fun run() {
        // The decode and render cadence is what the driver sees; keep it ahead of background work.
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        try {
            while (running) {
                try {
                    if (outputSurface !== requestedSurface) changeSurface(requestedSurface)
                    if (needsKeyFrame && outputSurface != null &&
                        System.nanoTime() - lastKeyFrameRequestNs >= KEY_FRAME_REQUEST_INTERVAL_NS
                    ) {
                        lastKeyFrameRequestNs = System.nanoTime()
                        Log.i(TAG, "video recovery key frame requested sent=${requestKeyFrame()}")
                    }
                    // Poll output independently of input arrival, including the final/static frame.
                    pump?.tick()
                    logVideoStats()
                    if (pump?.hasPending == true) {
                        check(System.nanoTime() - pendingSinceNs < INPUT_STALL_NS) {
                            "Video decoder input stalled; waiting for a new random access frame"
                        }
                        Thread.sleep(2)
                        continue
                    }
                    if (heldFrame != null && outputSurface == null) {
                        Thread.sleep(5)
                        continue
                    }
                    when (val job = heldFrame ?: queue.poll(5)) {
                        is VideoJob.Config -> configureDecoder(job)
                        is VideoJob.Frame -> {
                            // Preserve the initial random access picture until a Surface exists.
                            heldFrame = if (outputSurface == null) job else null
                            if (outputSurface != null) feed(job)
                        }
                        null -> Unit
                    }
                } catch (error: InterruptedException) {
                    throw error
                } catch (error: Exception) {
                    if (running) Log.e(TAG, "video decoder failed; restarting at random access", error)
                    releaseDecoder()
                    needsKeyFrame = true
                }
            }
        } catch (_: InterruptedException) {
            // Worker shut down.
        } finally {
            heldFrame?.accessUnit?.close()
            heldFrame = null
            releaseDecoder()
        }
    }

    private fun configureDecoder(config: VideoJob.Config) {
        val previous = lastConfig
        if (
            decoder != null &&
            previous?.codec == config.codec &&
            previous.codecData.contentEquals(config.codecData)
        ) {
            if (!duplicateConfigLogged) {
                duplicateConfigLogged = true
                Log.i(TAG, "video decoder config unchanged; keeping existing decoder")
            }
            return
        }
        lastConfig = config
        duplicateConfigLogged = false
        awaitingConfigLogged = false
        releaseDecoder()
        val surface = outputSurface ?: return
        val codec = config.codec
        val codecData = config.codecData
        val mime = if (codec == VideoCodec.H265) MediaFormat.MIMETYPE_VIDEO_HEVC
        else MediaFormat.MIMETYPE_VIDEO_AVC
        val csd: ByteArray
        val pps: ByteArray?
        if (codec == VideoCodec.H265) {
            csd = MediaCodecSupport.hevcCodecSpecificData(codecData)
            pps = null
        } else {
            val sets = MediaCodecSupport.avcParameterSets(codecData)
            require(sets.first.isNotEmpty() && sets.second.isNotEmpty()) { "Missing AVC parameter sets" }
            csd = START_CODE + sets.first
            pps = START_CODE + sets.second
        }
        require(csd.isNotEmpty()) { "Missing or invalid video parameter sets" }
        val parameters = VideoParameters.parse(codec, csd)
        val format = MediaFormat.createVideoFormat(mime, parameters.width, parameters.height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
            setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            if (pps != null) setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            // Unspecified VUI fields remain unspecified; do not force full range or BT.709.
            if (parameters.colorStandard != -1) setInteger(MediaFormat.KEY_COLOR_STANDARD, parameters.colorStandard)
            if (parameters.colorRange != -1) setInteger(MediaFormat.KEY_COLOR_RANGE, parameters.colorRange)
            if (parameters.colorTransfer != -1) setInteger(MediaFormat.KEY_COLOR_TRANSFER, parameters.colorTransfer)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        val next = createDecoder(mime)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                next.codecInfo.getCapabilitiesForType(mime)
                    .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
            ) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            next.configure(format, surface, null, 0)
            next.start()
        } catch (error: Exception) {
            next.release()
            throw error
        }
        decoder = next
        syncGate = VideoSyncGate(codec)
        pump = VideoDecodePump(object : VideoDecodePump.Port {
            override fun drain() = drainOutput(next)
            override fun queue(bytes: ByteArray, size: Int, presentationTimeUs: Long): Boolean {
                val index = next.dequeueInputBuffer(0)
                if (index < 0) {
                    inputRetries++
                    return false
                }
                val input = checkNotNull(next.getInputBuffer(index)) { "Missing video input buffer" }
                input.clear()
                check(size <= input.remaining()) { "Video access unit exceeds decoder input capacity" }
                input.put(bytes, 0, size)
                next.queueInputBuffer(index, 0, size, presentationTimeUs, 0)
                lastInputNs = System.nanoTime()
                inputCount++
                return true
            }
        })
        Log.i(TAG, "video SPS parameters=$parameters negotiated=${width}x$height inputFormat=$format")
        renderedFrameLogged = false
        submittedFrameLogged = false
        Log.i(TAG, "video decoder configured name=${next.name} mime=$mime; waiting for random access")
    }

    private fun createDecoder(mime: String): MediaCodec {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            mime == MediaFormat.MIMETYPE_VIDEO_HEVC &&
            preferSoftwareHevcDecoder
        ) {
            val software = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
                !it.isEncoder && it.isSoftwareOnly && mime in it.supportedTypes
            }
            if (software != null) {
                try {
                    return MediaCodec.createByCodecName(software.name)
                } catch (error: Exception) {
                    Log.w(TAG, "software HEVC decoder unavailable name=${software.name}", error)
                }
            }
        }
        return MediaCodec.createDecoderByType(mime)
    }

    private fun changeSurface(surface: Surface?) {
        if (outputSurface === surface) return
        outputSurface = surface
        if (surface == null) {
            releaseDecoder()
            Log.i(TAG, "video decoder detached from surface")
            return
        }
        val codec = decoder
        if (codec != null) {
            try {
                codec.setOutputSurface(surface)
                Log.i(TAG, "video decoder output surface updated")
                // The new Surface stays empty until the next picture, which a static screen never
                // sends (upstream 3e07bca).
                needsKeyFrame = true
                return
            } catch (error: Exception) {
                Log.w(TAG, "video decoder output surface update failed; reconfiguring", error)
            }
        }
        releaseDecoder()
        lastConfig?.let(::configureDecoder)
    }

    private fun feed(frame: VideoJob.Frame) {
        val accessUnit = frame.accessUnit
        // The picture's buffer goes back to the pool unless the pump took it.
        var handedOn = false
        try {
            if (decoder == null) {
                if (outputSurface == null) return
                val config = lastConfig
                if (config == null) {
                    // The phone emits its codec config (opcode=1) before the first
                    // frame; frames without one mean it skipped that step (seen with
                    // HEVC). Nudge it instead of dropping frames forever.
                    if (!awaitingConfigLogged) {
                        awaitingConfigLogged = true
                        Log.i(TAG, "video frames without codec config; requesting keyframe")
                    }
                    needsKeyFrame = true
                    return
                }
                configureDecoder(config)
            }
            val activePump = pump ?: return
            require(accessUnit.size > 0) { "Malformed video access unit" }
            if (syncGate?.accept(accessUnit.bytes, accessUnit.size) != true) {
                // RASL intentionally skipped after CRA does not mean sync was lost.
                if (syncGate?.waitingForRandomAccess == true) {
                    needsKeyFrame = true
                    syncSkips++
                }
                return
            }
            needsKeyFrame = false
            if (!submittedFrameLogged) {
                submittedFrameLogged = true
                Log.i(TAG, "video decoder first random access input bytes=${accessUnit.size}")
            }
            lastPtsUs = maxOf(lastPtsUs + 1, frame.receivedUs)
            activePump.submit(accessUnit.bytes, accessUnit.size, lastPtsUs, accessUnit::close)
            handedOn = true
            pendingSinceNs = System.nanoTime()
            activePump.tick()
        } finally {
            if (!handedOn) accessUnit.close()
        }
    }

    private fun drainOutput(codec: MediaCodec) {
        val info = drainInfo
        while (running) {
            val index = codec.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> logOutputFormat(codec.outputFormat)
                index >= 0 -> {
                    val render = outputSurface != null &&
                        info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                    outputCount++
                    maxOutputAgeUs = maxOf(maxOutputAgeUs, System.nanoTime() / 1000 - info.presentationTimeUs)
                    codec.releaseOutputBuffer(index, render)
                    lastOutputNs = System.nanoTime()
                    if (render) lastRenderRequestNs = lastOutputNs
                    if (render) {
                        // feed() assigns the System.nanoTime-based arrival as input PTS. This
                        // measurement assumes MediaCodec preserves that PTS in BufferInfo.
                        mediaMetricsMonitor?.recordVideoFrameRendered(
                            arrivalNs = info.presentationTimeUs * 1_000L,
                            renderedNs = System.nanoTime(),
                        )
                    }
                    if (render && !renderedFrameLogged) {
                        renderedFrameLogged = true
                        Log.i(TAG, "video decoder rendered first frame bytes=${info.size}")
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                else -> return
            }
        }
    }

    private fun logVideoStats() {
        val now = System.nanoTime()
        if (now - statsStartNs < 5_000_000_000L) return
        if (inputCount + outputCount + inputRetries + syncSkips > 0) {
            val seconds = (now - statsStartNs) / 1e9
            Log.i(TAG, "video stats inputFps=${inputCount / seconds} decodedFps=${outputCount / seconds} " +
                "inputRetries=$inputRetries syncSkips=$syncSkips queued=${queue.size} " +
                "maxOutputAgeMs=${maxOutputAgeUs / 1000} waitingForSync=${syncGate?.waitingForRandomAccess}")
        }
        statsStartNs = now
        inputCount = 0
        outputCount = 0
        inputRetries = 0
        syncSkips = 0
        maxOutputAgeUs = 0
    }

    private fun logOutputFormat(format: MediaFormat) {
        Log.i(
            TAG,
            "video decoder output format " +
                "size=${format.intOrNull(MediaFormat.KEY_WIDTH)}x" +
                "${format.intOrNull(MediaFormat.KEY_HEIGHT)} " +
                "stride=${format.intOrNull(MediaFormat.KEY_STRIDE)} " +
                "slice=${format.intOrNull(MediaFormat.KEY_SLICE_HEIGHT)} " +
                "standard=${format.intOrNull(MediaFormat.KEY_COLOR_STANDARD)} " +
                "range=${format.intOrNull(MediaFormat.KEY_COLOR_RANGE)} " +
                "transfer=${format.intOrNull(MediaFormat.KEY_COLOR_TRANSFER)}",
        )
    }

    @Synchronized
    private fun releaseDecoder() {
        val codec = decoder
        decoder = null
        pump?.clear()
        pump = null
        syncGate = null
        if (codec != null) {
            needsKeyFrame = true
            try {
                codec.stop()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                codec.release()
            } catch (_: Exception) {
                // Best effort.
            }
        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val MAX_INPUT_SIZE = 8 * 1024 * 1024
        const val INPUT_STALL_NS = 2_000_000_000L
        const val KEY_FRAME_REQUEST_INTERVAL_NS = 2_000_000_000L
        val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)
    }
}

private fun MediaFormat.intOrNull(key: String): Int? =
    if (!containsKey(key)) {
        null
    } else {
        try {
            getInteger(key)
        } catch (_: Exception) {
            null
        }
    }

/** Decodes AAC-LC/Opus to PCM and plays it, or plays wired LPCM directly. */
private class AudioRenderer(
    val format: AudioFormat,
    private val advancedAudioChannelMapping: Boolean,
    private val mainMediaAudioBufferDurationMs: Int,
    private val navigationAudioBufferDurationMs: Int,
    mediaMetricsMonitor: MediaMetricsMonitor?,
    private val mediaChannel: Int,
    private val navigationChannel: Int,
    private val phoneChannel: Int,
    private val diagnostic: (String) -> Unit,
) : Closeable {
    private class AudioPacket(val rtp: ByteArray, val sample: Int)

    private val queue = AudioPacketQueue<AudioPacket>(MAX_QUEUED_MS * MICROS_PER_MILLI) { packet ->
        AudioPacketDuration.of(format.codec, format.sampleRate, format.channels, packet.rtp)
    }
    private var startedNs = 0L
    private val navigationPrompt = NavigationAudioBuffer.isPromptStream(format.payloadType)
    private val sequence = RtpSequenceTracker()
    private val droppedPackets = AtomicInteger()
    private val drainReported = AtomicBoolean(false)
    @Volatile private var drainDeadlineNs = 0L
    private var lastStatsMs = 0L
    @Volatile private var running = true
    @Volatile private var started = false
    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null
    private var pcm = ByteArray(64 * 1024)
    private var playbackStarted = false
    private var prebufferBytes = 0
    private var lastUnderrunCheckNs = 0L
    private var reportedUnderruns = 0
    private var playbackBaseline: Int? = null
    private var drainBaseline: Int? = null
    private var drainEnd: Int? = null
    private var startThresholdBytes = 0
    private var fadeApplied = false
    private var firstAacPayloadLogged = false
    private var firstOpusShortPacketLogged = false
    private var firstInputQueuedLogged = false
    private var inputQueued = 0
    private var inputDropped = 0
    // Feeds that found every decoder input buffer taken, and the longest such wait: per stats line,
    // and for the whole stream.
    private var inputStalls = 0
    private var inputStallMaxNs = 0L
    private var inputStallMaxTotalNs = 0L
    private val rtpClock = if (format.codec == AudioCodecKind.OPUS) RtpClockProbe() else null
    // Music (AAC, LPCM) counts its RTP time at the sample rate; Opus calls may not.
    private val clockDrift = if (format.codec == AudioCodecKind.OPUS) null else AudioClockDrift(format.sampleRate)
    private var outputBuffers = 0
    private var firstPcmLogged = false
    private var trackBytesPerFrame = 0
    private var totalBytesWritten = 0L
    private var playbackHeadWraps = 0L
    private var lastPlaybackHeadRaw = 0L
    private var lastPlaybackHeadFrames = 0L
    private val audioTimestamp = AudioTimestamp()
    private var lastAudioTimestampQueryNs = 0L
    private var timestampHeadWraps = 0L
    private var lastTimestampHeadRaw = 0L
    private var lastTimestampHeadFrames = 0L
    private var latestOutputLatencyMs: Float? = null
    @Volatile private var mediaMetricsMonitor = mediaMetricsMonitor
    private val thread = Thread(::run, "carplay-audio").apply { isDaemon = true }

    fun start() {
        if (started) return
        started = true
        startedNs = System.nanoTime()
        thread.start()
    }

    fun submit(rtp: ByteArray, sample: Int) {
        if (!started) return
        // Timed here, on arrival: the worker takes packets at the pace the track plays them.
        clockDrift?.onPacket(sample, System.nanoTime())
        val dropped = queue.offer(AudioPacket(rtp, sample))
        if (dropped > 0 && droppedPackets.getAndAdd(dropped) == 0) {
            report("Audio queue over ${MAX_QUEUED_MS}ms type=${format.payloadType} audioType=${format.audioType}: " +
                "dropping the oldest packets to bound latency")
        }
    }

    fun setMediaMetricsMonitor(monitor: MediaMetricsMonitor?) {
        mediaMetricsMonitor = monitor
    }

    override fun close() {
        running = false
        thread.interrupt()
    }

    /**
     * End of stream: plays what is already queued and buffered, then releases. [maxDrainMs] bounds
     * the wait even if the worker is blocked, so a stuck output cannot hold the track.
     */
    fun finish(maxDrainMs: Long) {
        drainDeadlineNs = System.nanoTime() + maxDrainMs * NANOS_PER_MILLI
        if (!started || !running) {
            close()
            return
        }
        queue.offer(END_OF_STREAM)
        Thread({
            try {
                Thread.sleep(maxDrainMs)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (thread.isAlive && drainReported.compareAndSet(false, true)) {
                report("Audio stream drain limit reached type=${format.payloadType} " +
                    "audioType=${format.audioType} limitMs=$maxDrainMs")
            }
            close()
        }, "carplay-audio-drain-limit").apply { isDaemon = true }.start()
    }

    private fun run() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        try {
            when (format.codec) {
                AudioCodecKind.AAC_LC -> configureCodec(MediaFormat.MIMETYPE_AUDIO_AAC)
                AudioCodecKind.OPUS -> configureCodec(MediaFormat.MIMETYPE_AUDIO_OPUS)
                AudioCodecKind.LPCM -> Unit
            }
            createTrack()
            while (running) {
                val packet = queue.take()
                if (packet === END_OF_STREAM) {
                    drain()
                    break
                }
                handle(packet)
            }
        } catch (_: InterruptedException) {
            // Worker shut down.
        } catch (error: Exception) {
            if (running) Log.e(TAG, "audio renderer worker failed", error)
        } finally {
            release()
        }
    }

    /** Waits until everything written has been played, or the drain deadline passes. */
    private fun drain() {
        val track = track ?: return
        if (trackBytesPerFrame <= 0) return
        val written = totalBytesWritten / trackBytesPerFrame
        if (!playbackStarted) {
            if (written == 0L) return
            playbackBaseline = runCatching { track.underrunCount }.getOrNull()
            track.play() // A prompt shorter than the start-up buffer still plays.
            playbackStarted = true
        }
        val startNs = System.nanoTime()
        drainBaseline = runCatching { track.underrunCount }.getOrNull()
        val pendingMs = framesToMs(written - playbackHeadFrames(track))
        var complete = false
        try {
            while (running && System.nanoTime() < drainDeadlineNs) {
                if (playbackHeadFrames(track) >= written) {
                    complete = true
                    break
                }
                Thread.sleep(DRAIN_POLL_MS)
            }
            // The mixer has taken the last frames; give the output a moment before release.
            if (complete) Thread.sleep(DRAIN_TAIL_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        drainEnd = runCatching { track.underrunCount }.getOrNull()
        if (drainReported.compareAndSet(false, true)) {
            report("Audio stream drained type=${format.payloadType} audioType=${format.audioType} " +
                "pendingMs=$pendingMs drainMs=${(System.nanoTime() - startNs) / NANOS_PER_MILLI} " +
                "complete=$complete")
        }
    }

    private fun framesToMs(frames: Long): Long = frames.coerceAtLeast(0L) * 1_000L / format.sampleRate

    /** Buffer level, packet counts and underruns; written every [STATS_INTERVAL_MS] and at the end. */
    private fun reportStats(label: String, final: Boolean = false) {
        val track = track
        val bufferedMs = if (track != null && trackBytesPerFrame > 0) {
            framesToMs(totalBytesWritten / trackBytesPerFrame - playbackHeadFrames(track))
        } else {
            0L
        }
        val underruns = track?.let { runCatching { it.underrunCount }.getOrNull() } ?: reportedUnderruns
        // `dropped` counts packets the queue gave up to bound latency; `decoderDropped` those the
        // decoder had no input buffer for, which the queue figures cannot show.
        val decoder = if (format.codec == AudioCodecKind.LPCM) {
            ""
        } else {
            val stallMaxNs = if (final) inputStallMaxTotalNs else inputStallMaxNs
            " decoderDropped=$inputDropped decoderStalls=$inputStalls decoderStallMaxMs=${stallMaxNs / NANOS_PER_MILLI}"
        }
        val clock = if (track != null && playbackStarted) {
            clockDrift?.describe(playbackHeadFrames(track), underruns, System.nanoTime())?.let { " $it" }.orEmpty()
        } else {
            ""
        }
        val phases = if (final && format.payloadType == 101) {
            fun delta(a: Int?, b: Int?) = if (a == null || b == null || b < a) "unknown" else (b - a).toString()
            " playingUnderruns=${delta(playbackBaseline, drainBaseline)} drainUnderruns=${delta(drainBaseline, drainEnd)}" +
                " postDrainUnderruns=${delta(drainEnd, underruns)}"
        } else ""
        report("$label type=${format.payloadType} audioType=${format.audioType} bufferedMs=$bufferedMs " +
            "queuedMs=${queue.queuedMs} ${sequence.describe()} dropped=${droppedPackets.get()} underruns=$underruns$phases" +
            decoder + clock)
        inputStallMaxNs = 0L
    }

    private fun report(message: String) {
        Log.i(TAG, message)
        runCatching { diagnostic(message) }
    }

    private fun configureCodec(mime: String) {
        val mediaFormat = MediaFormat().apply {
            setString(MediaFormat.KEY_MIME, mime)
            setInteger(MediaFormat.KEY_SAMPLE_RATE, format.sampleRate)
            setInteger(MediaFormat.KEY_CHANNEL_COUNT, format.channels)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                setInteger(MediaFormat.KEY_IS_ADTS, 1)
                setByteBuffer("csd-0", ByteBuffer.wrap(aacAudioSpecificConfig()))
            } else {
                setByteBuffer("csd-0", ByteBuffer.wrap(opusHead()))
                setByteBuffer("csd-1", ByteBuffer.wrap(opusCodecDelay()))
                setByteBuffer("csd-2", ByteBuffer.wrap(opusSeekPreRoll()))
            }
        }
        if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
            Log.i(
                TAG,
                "audio AAC config rate=${format.sampleRate} channels=${format.channels} " +
                    "csd0=${aacAudioSpecificConfig().toHexString()}",
            )
        }
        codec = try {
            MediaCodec.createDecoderByType(mime).also {
                it.configure(mediaFormat, null, null, 0)
                it.start()
                Log.i(TAG, "audio decoder configured mime=$mime name=${it.name}")
            }
        } catch (error: Exception) {
            Log.e(TAG, "audio decoder configuration failed mime=$mime", error)
            null
        }
    }

    private fun createTrack() {
        val encoding = AndroidAudioFormat.ENCODING_PCM_16BIT
        val trackChannelCount = if (format.channels >= 2) 2 else 1
        val channelMask = if (trackChannelCount == 2) AndroidAudioFormat.CHANNEL_OUT_STEREO
        else AndroidAudioFormat.CHANNEL_OUT_MONO
        val minBuffer = AudioTrack.getMinBufferSize(format.sampleRate, channelMask, encoding)
        if (minBuffer <= 0) {
            Log.e(TAG, "AudioTrack buffer size unavailable rate=${format.sampleRate} channels=${format.channels}")
            return
        }
        val configuredMainMediaBuffer = MainMediaAudioBuffer.isMainMedia(
            audioType = format.audioType,
            payloadType = format.payloadType,
        )
        // Music is prefilled to the configured duration before it starts, so a Wi-Fi pause shorter
        // than that drains the buffer instead of going silent; the track keeps headroom above it so
        // prefill writes never block before play().
        val configuredBytes = if (configuredMainMediaBuffer) {
            MainMediaAudioBuffer.bufferSizeBytes(
                durationMs = mainMediaAudioBufferDurationMs,
                sampleRate = format.sampleRate,
                channelCount = trackChannelCount,
                minBufferBytes = minBuffer,
            )
        } else {
            0
        }
        // Navigation prompts start after the configured buffer; the default 80 ms matches the
        // system minimum, so the default sizes below equal the generic ones.
        val navigationBytes = if (navigationPrompt) {
            NavigationAudioBuffer.startBytes(navigationAudioBufferDurationMs, format.sampleRate, trackChannelCount)
        } else {
            0
        }
        val bufferBytes = when {
            configuredMainMediaBuffer -> configuredBytes + maxOf(minBuffer, MIN_TRACK_BUFFER_BYTES)
            navigationPrompt -> maxOf(
                minBuffer * 4,
                MIN_TRACK_BUFFER_BYTES,
                navigationBytes + maxOf(minBuffer, MIN_TRACK_BUFFER_BYTES),
            )
            else -> maxOf(minBuffer * 4, MIN_TRACK_BUFFER_BYTES)
        }
        startThresholdBytes = when {
            configuredMainMediaBuffer -> configuredBytes
            navigationPrompt -> maxOf(minBuffer, MIN_START_BUFFER_BYTES, navigationBytes)
            else -> maxOf(minBuffer, MIN_START_BUFFER_BYTES)
        }
        track = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes())
            .setAudioFormat(
                AndroidAudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(format.sampleRate)
                    .setChannelMask(channelMask)
                    .build(),
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        // AudioTrack consumes 16-bit PCM, so frame size follows the channel mask configured above.
        trackBytesPerFrame = trackChannelCount * BYTES_PER_PCM_16_SAMPLE
        val prepared = "audio track prepared type=${format.payloadType} audioType=${format.audioType} " +
            "codec=${format.codec} " +
            "rate=${format.sampleRate} channels=${format.channels} " +
            "bufferBytes=$bufferBytes prefillBytes=$startThresholdBytes " +
            "readyAfterMs=${(System.nanoTime() - startedNs) / NANOS_PER_MILLI} queuedMs=${queue.queuedMs}" +
            when {
                configuredMainMediaBuffer ->
                    " configuredDurationMs=${MainMediaAudioBuffer.sanitizeDurationMs(mainMediaAudioBufferDurationMs)}"
                navigationPrompt ->
                    " navigationBufferMs=${NavigationAudioBuffer.sanitizeDurationMs(navigationAudioBufferDurationMs)}"
                else -> ""
            }
        Log.i(TAG, prepared)
        runCatching { diagnostic(prepared) }
    }

    private fun aacAudioSpecificConfig(): ByteArray {
        val frequencyIndex = MediaCodecSupport.aacFrequencyIndex(format.sampleRate)
        val value = (AAC_OBJECT_TYPE_LC shl 11) or
            (frequencyIndex shl 7) or
            (format.channels.coerceIn(1, 7) shl 3)
        return byteArrayOf((value ushr 8).toByte(), value.toByte())
    }

    private fun audioAttributes(): AudioAttributes {
        val mode = if (advancedAudioChannelMapping) {
            AudioChannelMappingMode.AUTOMOTIVE_BUS
        } else {
            AudioChannelMappingMode.MOBILE_COMPATIBLE
        }
        val selection = AudioChannelMapper.map(
            audioType = format.audioType,
            payloadType = format.payloadType,
            mode = mode,
        )
        val usage = usageFor(selection.channel)
        val contentType = contentTypeFor(selection.contentType)
        val streamOverride = when (selection.channel) {
            AudioChannel.MEDIA -> mediaChannel
            AudioChannel.NAVIGATION -> navigationChannel
            AudioChannel.PHONE -> phoneChannel
            else -> VehicleAudioChannel.AUTOMATIC
        }
        return (VehicleAudioChannel.attributes(streamOverride) ?: AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(contentType)
            .build())
            .also {
                val message = "audio route type=${format.payloadType} audioType=${format.audioType} " +
                    "mode=$mode channel=${selection.channel} " +
                    "usage=$usage contentType=$contentType streamOverride=$streamOverride"
                Log.i(TAG, message)
                runCatching { diagnostic(message) }
            }
    }

    private fun usageFor(channel: AudioChannel): Int = when (channel) {
        AudioChannel.MEDIA -> AudioAttributes.USAGE_MEDIA
        AudioChannel.PHONE -> AudioAttributes.USAGE_VOICE_COMMUNICATION
        AudioChannel.ASSISTANT -> AudioAttributes.USAGE_ASSISTANT
        AudioChannel.NAVIGATION -> AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
    }

    private fun contentTypeFor(contentType: AudioContentType): Int = when (contentType) {
        AudioContentType.MUSIC -> AudioAttributes.CONTENT_TYPE_MUSIC
        AudioContentType.SPEECH -> AudioAttributes.CONTENT_TYPE_SPEECH
    }

    /** Minimal OpusHead CSD for the mono 48 kHz stream CarPlay negotiates. */
    private fun opusHead(): ByteArray {
        val head = ByteArray(19)
        "OpusHead".toByteArray(Charsets.US_ASCII).copyInto(head, 0)
        head[8] = 1
        head[9] = format.channels.toByte()
        head[10] = 0x38
        head[11] = 0x01
        head[12] = format.sampleRate.toByte()
        head[13] = (format.sampleRate ushr 8).toByte()
        head[14] = (format.sampleRate ushr 16).toByte()
        head[15] = (format.sampleRate ushr 24).toByte()
        return head
    }

    private fun opusCodecDelay(): ByteArray =
        java.nio.ByteBuffer.allocate(8)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(OPUS_CODEC_DELAY_NANOS)
            .array()

    private fun opusSeekPreRoll(): ByteArray =
        java.nio.ByteBuffer.allocate(8)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putLong(OPUS_SEEK_PRE_ROLL_NANOS)
            .array()

    private fun handle(packet: AudioPacket) {
        val rtp = packet.rtp
        sequence.onPacket(rtp)
        val nowMs = SystemClock.elapsedRealtime()
        if (lastStatsMs == 0L) {
            lastStatsMs = nowMs
        } else if (nowMs - lastStatsMs >= STATS_INTERVAL_MS) {
            lastStatsMs = nowMs
            reportStats("Audio stats")
        }
        val timestampUs = sampleTimestampUs(packet.sample)
        when (format.codec) {
            AudioCodecKind.LPCM -> writePcm(byteSwapS16(rtp.copyOfRange(12, rtp.size)))
            AudioCodecKind.AAC_LC -> {
                val accessUnit = rtp.copyOfRange(12, rtp.size)
                if (accessUnit.isNotEmpty()) {
                    if (!firstAacPayloadLogged) {
                        firstAacPayloadLogged = true
                        Log.i(
                            TAG,
                            "audio AAC access unit bytes=${accessUnit.size} " +
                                "head=${accessUnit.copyOf(minOf(accessUnit.size, 16)).toHexString()}",
                        )
                    }
                    feedCodec(
                        MediaCodecSupport.adtsFrame(accessUnit, format.sampleRate, format.channels),
                        timestampUs,
                    )
                }
            }
            AudioCodecKind.OPUS -> {
                val accessUnit = rtp.copyOfRange(12, rtp.size)
                if (accessUnit.size < MIN_OPUS_PACKET_BYTES) {
                    if (!firstOpusShortPacketLogged) {
                        firstOpusShortPacketLogged = true
                        Log.i(
                            TAG,
                            "audio Opus skipping short packet bytes=${accessUnit.size} " +
                                "head=${accessUnit.toHexString()}",
                        )
                    }
                    return
                }
                noteRtpClock(rtp, packet.sample)
                feedCodec(accessUnit, timestampUs)
            }
        }
    }

    /** Once per Opus stream: the clock its RTP timestamps count at, beside the one /feedback assumes. */
    private fun noteRtpClock(rtp: ByteArray, sample: Int) {
        val probe = rtpClock ?: return
        val sequence = ((rtp[2].toInt() and 0xff) shl 8) or (rtp[3].toInt() and 0xff)
        val measuredHz = probe.onPacket(
            sequence = sequence,
            timestamp = sample.toLong() and UINT32_MASK,
            durationUs = AudioPacketDuration.opusUs(rtp, RTP_HEADER_BYTES),
        ) ?: return
        report("Audio RTP clock type=${format.payloadType} audioType=${format.audioType} codec=${format.codec} " +
            "measuredHz=$measuredHz feedbackHz=${format.rtpClockRate}")
    }

    private fun sampleTimestampUs(sample: Int): Long =
        (sample.toLong() and 0xffff_ffffL) * 1_000_000L / format.sampleRate

    private fun feedCodec(payload: ByteArray, presentationTimeUs: Long) {
        val codec = codec ?: return
        // While a blocking track write holds this thread, decoded output can fill up and the decoder
        // then keeps every input buffer. Waiting 10 ms once and dropping the packet cut about 21 ms
        // of music each time (DiPlay #381, every 10-20 s on a DiLink 3.0), so drain and ask again,
        // but for 100 ms at most: DiPlay's first 500 ms let a slowed decoder fall ever further behind
        // and the track underran every few seconds (DiPlay #649).
        val acquired = DecoderInputPump.acquire(
            running = { running },
            drain = { drainCodec(codec) },
            dequeue = { codec.dequeueInputBuffer(INPUT_TIMEOUT_US) },
            timeoutNs = AUDIO_INPUT_WAIT_NS,
        )
        noteInputStall(acquired.stalledNs)
        val index = acquired.index
        if (index < 0) {
            // A renderer that is shutting down gives up at once; that is not a dropped packet.
            if (!running) return
            inputDropped++
            if (inputDropped == 1) {
                report("Audio decoder input unavailable type=${format.payloadType} audioType=${format.audioType} " +
                    "codec=${format.codec} stalledMs=${acquired.stalledNs / NANOS_PER_MILLI} queued=$inputQueued; " +
                    "packet dropped")
            }
            return
        }
        val input = codec.getInputBuffer(index) ?: return
        input.clear()
        if (payload.size <= input.remaining()) {
            input.put(payload)
            codec.queueInputBuffer(index, 0, payload.size, presentationTimeUs, 0)
            inputQueued++
            if (!firstInputQueuedLogged) {
                firstInputQueuedLogged = true
                Log.i(
                    TAG,
                    "audio decoder first input codec=${format.codec} bytes=${payload.size} " +
                        "head=${payload.copyOf(minOf(payload.size, 16)).toHexString()}",
                )
            }
        } else {
            codec.queueInputBuffer(index, 0, 0, 0, 0)
            inputDropped++
        }
        drainCodec(codec)
    }

    private fun noteInputStall(stalledNs: Long) {
        if (stalledNs <= 0L) return
        inputStalls++
        if (stalledNs > inputStallMaxNs) inputStallMaxNs = stalledNs
        if (stalledNs > inputStallMaxTotalNs) inputStallMaxTotalNs = stalledNs
    }

    private fun drainCodec(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val index = codec.dequeueOutputBuffer(info, 0)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                index >= 0 -> {
                    val size = info.size
                    if (size > 0) {
                        outputBuffers++
                        if (outputBuffers == 1 || outputBuffers % DECODED_BUFFER_LOG_INTERVAL == 0) {
                            Log.i(
                                TAG,
                                "audio decoder output codec=${format.codec} " +
                                    "buffers=$outputBuffers bytes=$size " +
                                    "queued=$inputQueued dropped=$inputDropped",
                            )
                        }
                    }
                    if (size > 0) {
                        val output = codec.getOutputBuffer(index)
                        if (output != null) {
                            if (size > pcm.size) pcm = ByteArray(size)
                            output.position(info.offset)
                            output.limit(info.offset + size)
                            output.get(pcm, 0, size)
                            writePcm(pcm, 0, size)
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                else -> return
            }
        }
    }

    private fun writePcm(data: ByteArray, offset: Int = 0, length: Int = data.size) {
        val track = track ?: return
        if (!firstPcmLogged && length > 0) {
            firstPcmLogged = true
            val end = minOf(data.size, offset + minOf(length, 16))
            Log.i(
                TAG,
                "audio first PCM type=${format.payloadType} bytes=$length " +
                    "head=${data.copyOfRange(offset, end).toHexString()}",
            )
        }
        if (!fadeApplied) {
            applyFadeIn(data, offset, length)
            fadeApplied = true
        }
        var written = 0
        while (written < length && running) {
            val writeLength = if (playbackStarted) {
                length - written
            } else {
                minOf(length - written, PREBUFFER_WRITE_CHUNK_BYTES)
            }
            val count = track.write(data, offset + written, writeLength, AudioTrack.WRITE_BLOCKING)
            if (count <= 0) break
            written += count
            totalBytesWritten += count
            val monitor = mediaMetricsMonitor
            if (monitor != null) {
                val nowNs = System.nanoTime()
                val totalFramesWritten = totalBytesWritten / trackBytesPerFrame
                monitor.recordAudioBuffer(
                    totalFramesWritten = totalFramesWritten,
                    playbackHeadFrames = playbackHeadFrames(track),
                    sampleRate = format.sampleRate,
                    nowNs = nowNs,
                    outputLatencyMs = outputLatencyMs(track, totalFramesWritten, nowNs),
                )
            }
            if (!playbackStarted) {
                prebufferBytes += count
                if (prebufferBytes >= startThresholdBytes) {
                    playbackBaseline = runCatching { track.underrunCount }.getOrNull()
                    track.play()
                    playbackStarted = true
                    Log.i(TAG, "audio playback started type=${format.payloadType}")
                }
            }
        }
        if (playbackStarted) reportUnderruns(track)
    }

    /** Underruns are audible gaps: the track ran out of data. Checked at most once a second. */
    private fun reportUnderruns(track: AudioTrack) {
        val nowNs = System.nanoTime()
        if (nowNs - lastUnderrunCheckNs < UNDERRUN_CHECK_INTERVAL_NS) return
        lastUnderrunCheckNs = nowNs
        val total = runCatching { track.underrunCount }.getOrNull() ?: return
        if (total <= reportedUnderruns) return
        val message = "Audio underrun type=${format.payloadType} audioType=${format.audioType}: " +
            "+${total - reportedUnderruns} (total $total)"
        reportedUnderruns = total
        Log.w(TAG, message)
        runCatching { diagnostic(message) }
    }

    private fun playbackHeadFrames(track: AudioTrack): Long {
        val raw = track.playbackHeadPosition.toLong() and UINT32_MASK
        if (raw < lastPlaybackHeadRaw && lastPlaybackHeadRaw - raw > UINT32_HALF_RANGE) {
            playbackHeadWraps++
        }
        lastPlaybackHeadRaw = raw
        val unwrapped = playbackHeadWraps * UINT32_MODULUS + raw
        lastPlaybackHeadFrames = maxOf(lastPlaybackHeadFrames, unwrapped)
        return lastPlaybackHeadFrames
    }

    private fun outputLatencyMs(
        track: AudioTrack,
        totalFramesWritten: Long,
        nowNs: Long,
    ): Float? {
        if (!playbackStarted) return null
        if (nowNs - lastAudioTimestampQueryNs < AUDIO_TIMESTAMP_INTERVAL_NS) {
            return latestOutputLatencyMs
        }
        lastAudioTimestampQueryNs = nowNs
        if (!track.getTimestamp(audioTimestamp)) {
            latestOutputLatencyMs = null
            return null
        }
        val raw = audioTimestamp.framePosition and UINT32_MASK
        if (raw < lastTimestampHeadRaw && lastTimestampHeadRaw - raw > UINT32_HALF_RANGE) {
            timestampHeadWraps++
        }
        lastTimestampHeadRaw = raw
        val unwrapped = timestampHeadWraps * UINT32_MODULUS + raw
        lastTimestampHeadFrames = maxOf(lastTimestampHeadFrames, unwrapped)
        val elapsedNs = (nowNs - audioTimestamp.nanoTime).coerceAtLeast(0L)
        val elapsedFrames = (elapsedNs.toDouble() * format.sampleRate / NANOS_PER_SECOND).toLong()
        val presentedFrames = minOf(totalFramesWritten, lastTimestampHeadFrames + elapsedFrames)
        return MediaMetricsMonitor.audioLatencyMs(
            totalFramesWritten,
            presentedFrames,
            format.sampleRate,
        ).also { latestOutputLatencyMs = it }
    }

    private fun applyFadeIn(data: ByteArray, offset: Int, length: Int) {
        val samples = (length - length % 2) / 2
        val fadeSamples = minOf(samples, maxOf(1, format.sampleRate / 100))
        for (index in 0 until fadeSamples) {
            val position = offset + index * 2
            val sample = (data[position].toInt() and 0xff) or (data[position + 1].toInt() shl 8)
            val scaled = (sample.toLong() * (index + 1) / fadeSamples).toInt()
            data[position] = scaled.toByte()
            data[position + 1] = (scaled shr 8).toByte()
        }
    }

    private fun byteSwapS16(source: ByteArray): ByteArray {
        for (index in 0 until source.size - 1 step 2) {
            val tmp = source[index]
            source[index] = source[index + 1]
            source[index + 1] = tmp
        }
        return source
    }

    @Synchronized
    private fun release() {
        if (sequence.received > 0) runCatching { reportStats("Audio stream final stats", final = true) }
        val codec = codec
        this.codec = null
        if (codec != null) {
            try {
                codec.stop()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                codec.release()
            } catch (_: Exception) {
                // Best effort.
            }
        }
        val track = track
        this.track = null
        if (track != null) {
            try {
                track.pause()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                track.flush()
            } catch (_: Exception) {
                // Best effort.
            }
            try {
                track.release()
            } catch (_: Exception) {
                // Best effort.
            }
        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val AAC_OBJECT_TYPE_LC = 2
        const val MIN_OPUS_PACKET_BYTES = 4
        const val OPUS_CODEC_DELAY_NANOS = 6_500_000L
        const val OPUS_SEEK_PRE_ROLL_NANOS = 80_000_000L
        const val INPUT_TIMEOUT_US = 10_000L
        /** The longest a packet waits for a decoder input buffer before it is dropped. */
        const val AUDIO_INPUT_WAIT_NS = 100_000_000L
        const val RTP_HEADER_BYTES = 12
        /** Audio waiting for the output; covers creating the output (about 1.2 s seen on a BYD head unit). */
        const val MAX_QUEUED_MS = 2_000L
        const val MICROS_PER_MILLI = 1_000L
        const val UNDERRUN_CHECK_INTERVAL_NS = 1_000_000_000L
        const val MIN_TRACK_BUFFER_BYTES = 16 * 1024
        const val MIN_START_BUFFER_BYTES = 4 * 1024
        const val PREBUFFER_WRITE_CHUNK_BYTES = 2 * 1024
        const val DECODED_BUFFER_LOG_INTERVAL = 50
        const val AUDIO_TIMESTAMP_INTERVAL_NS = 200_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val BYTES_PER_PCM_16_SAMPLE = 2
        const val UINT32_MASK = 0xffff_ffffL
        const val UINT32_HALF_RANGE = 0x8000_0000L
        const val UINT32_MODULUS = 0x1_0000_0000L
        const val STATS_INTERVAL_MS = 10_000L
        const val DRAIN_POLL_MS = 10L
        const val DRAIN_TAIL_MS = 40L
        /** Queued after the last packet; the worker drains the track when it reaches this. */
        val END_OF_STREAM = AudioPacket(ByteArray(0), 0)
    }
}
