package com.bnyro.clock.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import com.bnyro.clock.telemetry.Telemetry
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The Bluetooth headset copy of a ringing alarm/timer, played by an
 * AudioTrack.
 *
 * WHY AUDIOTRACK (v41): a single MediaPlayer cannot output to two devices,
 * and on the Pixel 8a + Jabra Evolve2 75 (Android 16) MediaPlayer's
 * setPreferredDevice for a second USAGE_ALARM player was ACCEPTED (boolean
 * true, readback showed the headset) but audio policy never honoured it -
 * getRoutedDevice reported the built-in speaker for the whole 6 s confirm
 * window, at every routing event. AudioTrack routing is per-track in
 * AudioFlinger and is the remaining public routing surface.
 *
 * WHY THE BUFFERED DECODE (v42): MediaExtractor file-descriptor data sources
 * fail on non-seekable provider streams, and the DEFAULT alarm sound is
 * `content://settings/system/alarm_alert` - a Settings-provider alias whose
 * MediaExtractor.setDataSource(context, uri, null) open throws "Failed to
 * instantiate extractor" (v41 on the Pixel 8a). The source is therefore read
 * through ContentResolver.openInputStream into a bounded byte array and fed
 * to MediaExtractor as a MediaDataSource, which covers the settings aliases,
 * media-store and document-provider URIs the picker can pick.
 *
 * So the ring is played TWICE: the service's own MediaPlayer stays pinned
 * to the built-in speaker at full system alarm volume (AudioDeviceHelper),
 * and this class plays the same sound into a connected Bluetooth A2DP/LE
 * audio device at a separate gain from the "Bluetooth volume" slider
 * (Preferences.bluetoothVolumeKey). Speaker and Bluetooth live on different
 * AudioFlinger output threads, so both can sound at once. The AudioTrack
 * carries USAGE_ALARM / CONTENT_TYPE_SONIFICATION like the speaker copy.
 * The decoded PCM loops in a static AudioTrack buffer.
 *
 * setPreferredDevice is only a request, so a guard verifies the ACTUAL
 * route while playing (getRoutedDevice + OnRoutingChangedListener -
 * AudioTrack implements AudioRouting) in two phases:
 *
 * - CONFIRM phase: the copy starts MUTED and waits (re-pinning) for the
 *   platform to actually route it to the headset. While unconfirmed the
 *   player would otherwise sit on the speaker device on top of the
 *   full-volume speaker copy; gain 0 keeps "never two AUDIBLE copies into
 *   one device" true for the whole wait. If the route has not engaged
 *   after CONFIRM_GRACE_MS of ACTUAL PLAYBACK - the clock starts when the
 *   track starts, not at copy creation, so decode time never consumes the
 *   window (v43) - the copy is dropped.
 * - STEADY phase (route confirmed, copy unmuted at the slider gain): a
 *   reroute away from the headset mutes FIRST, then re-pins; the copy
 *   recovers (unmutes) if the route returns within RECONFIRM_GRACE_MS, and
 *   is dropped if the misroute persists, if it lands on the same device as
 *   the speaker copy for longer than SAME_DEVICE_GRACE_MS, or if the
 *   headset disconnects. A mid-ring Bluetooth disconnect never affects the
 *   speaker copy, which keeps ringing regardless.
 *
 * All state changes log under the "ClockRinger" tag with elapsed
 * timestamps: intended device type, actual routed device (type + name),
 * gain, setPreferredDevice boolean + readback, and every routing event -
 * the real-device dual-output test is verified from logcat over ADB. If
 * the AudioTrack route ALSO never engages, that is the platform-limitation
 * proof the agent needs: the drop reason names the last observed device.
 *
 * Note: the Bluetooth copy lags the speaker by the headset's latency
 * (~150-300 ms for A2DP). Accepted deliberately; the speaker is not delayed
 * to compensate (a room-hearable ring must not wait on a radio).
 */
class BluetoothRinger(private val context: Context, private val source: String) {

    private val handler = Handler(Looper.getMainLooper())
    private val stopped = AtomicBoolean(false)

    /** One decode at a time; daemon threads survive ringer rebuilds. */
    private var decodeTask: java.util.concurrent.Future<*>? = null

    private var track: AudioTrack? = null
    private var intended: AudioDeviceInfo? = null
    private var gain = 0f
    private var startedAt = 0L

    /** False until the platform has routed the copy to the headset; muted until then. */
    private var confirmed = false

    /** When the current mis-route stretch began (0 = routed as intended). */
    private var misAt = 0L

    /** Last routed "type/name" observation (change-logging during confirm). */
    private var lastObserved: String? = null
    private var sameDeviceTicks = 0
    private var firstSameDeviceAt = 0L

    /** Actual routed device of the speaker copy, read fresh (null when unknown). */
    private var speakerRouted: (() -> AudioDeviceInfo?)? = null

    /** True while a Bluetooth copy is (still) playing. */
    fun isActive(): Boolean = track != null

    /**
     * Start the headset copy of [uri] (same sound/looping/attributes as the
     * speaker copy) at [gain]. No-op (returns false) when no Bluetooth output
     * device is connected - behaviour is then exactly the speaker-only
     * status quo. Decoding happens off the main thread; the copy is guarded
     * and can be [stop]ped at any point, including mid-decode.
     */
    fun start(uri: Uri, gain: Float, speakerRouted: () -> AudioDeviceInfo?): Boolean {
        stop()
        this.gain = gain
        this.speakerRouted = speakerRouted
        val device = findBluetoothOutput(audioManager(context)) ?: run {
            Log.i(TAG, "$source: no bluetooth output device connected; speaker only")
            return false
        }
        Log.i(
            TAG,
            "$source: starting bluetooth copy: intended type=${device.type} " +
                "name=${device.productName} gain=$gain"
        )
        startedAt = SystemClock.elapsedRealtime()
        stopped.set(false)
        decodeTask = DECODER.submit { decodeAndBegin(uri, device) }
        Telemetry.event(
            "bt_copy_start",
            mapOf("source" to source, "gain" to gain, "deviceType" to device.type)
        )
        return true
    }

    /** Stop and release the copy. Idempotent, never throws (called on every stop path). */
    fun stop() {
        stopped.set(true)
        handler.removeCallbacks(verifyTick)
        decodeTask?.cancel(true)
        track?.let { t ->
            runCatching { t.pause() }
            runCatching { t.stop() }
            runCatching { t.release() }
            Log.i(TAG, "$source: bluetooth copy stopped")
        }
        track = null
        intended = null
        confirmed = false
        misAt = 0L
        lastObserved = null
    }

    /** Decodes [uri] off-main, then hands playback setup to the main thread. */
    private fun decodeAndBegin(uri: Uri, device: AudioDeviceInfo) {
        if (stopped.get()) return
        try {
            val pcm = decodePcm(context, uri, stopped)
            if (stopped.get()) return
            Log.i(
                TAG,
                "$source: decode ok from scheme=${uri.scheme ?: "?"}:// - " +
                    "pcm ${pcm.sampleRate}Hz ${pcm.channelCount}ch ${pcm.bytes.size}B " +
                    "(${pcm.decodeMs}ms)"
            )
            handler.post { beginPlayback(pcm, device) }
        } catch (e: Exception) {
            if (stopped.get()) return
            handler.post {
                Log.e(TAG, "$source: bluetooth copy failed to decode $uri", e)
                Telemetry.event(
                    "bt_copy_error",
                    mapOf("source" to source, "what" to e.javaClass.simpleName)
                )
                drop("decode_failed")
            }
        }
    }

    /** Creates the static-loop AudioTrack, pins it, starts MUTED, arms the guard. */
    private fun beginPlayback(pcm: PcmData, device: AudioDeviceInfo) {
        if (stopped.get()) return
        val mask = when (pcm.channelCount) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            else -> {
                Log.w(TAG, "$source: unsupported ringtone channel count ${pcm.channelCount}")
                drop("unsupported_channels_${pcm.channelCount}")
                return
            }
        }
        val bytesPerFrame = pcm.channelCount * 2 // always 16-bit (float is converted)
        val frames = pcm.bytes.size / bytesPerFrame
        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(NotificationHelper.audioAttributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(pcm.sampleRate)
                        .setChannelMask(mask)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.bytes.size)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "$source: AudioTrack create failed", e)
            drop("track_create_failed")
            return
        }
        try {
            t.write(pcm.bytes, 0, pcm.bytes.size, AudioTrack.WRITE_BLOCKING)
            val loop = t.setLoopPoints(0, frames, -1) // loop the whole buffer forever
            if (loop != 0) {
                Log.w(TAG, "$source: setLoopPoints -> $loop")
                drop("loop_points_failed_$loop")
                runCatching { t.release() }
                return
            }
            // the confirm-grace clock starts at PLAYBACK, not copy creation:
            // decode of long ringtones takes seconds (v42 retest: 6.6 s for the
            // default alarm) and must not consume the 5 s verdict window - the
            // v42 run's window had already expired when the track started, so
            // the copy was judged on ~7 ms of playback. Decode time stays
            // visible in the decode-ok log line. Reset BEFORE the listener is
            // registered so no event can ever see a stale clock.
            startedAt = SystemClock.elapsedRealtime()
            // pin BEFORE play (same order as the speaker copy). Boolean return
            // AND readback both logged - this is the AudioTrack routing probe.
            val pinned = runCatching { t.setPreferredDevice(device) }.getOrDefault(false)
            val pinnedDevice = runCatching { t.preferredDevice }.getOrNull()
            Log.i(
                TAG,
                "$source: setPreferredDevice(type=${device.type} " +
                    "name=${device.productName}) -> $pinned; preferredDevice now " +
                    "type=${pinnedDevice?.type} name=${pinnedDevice?.productName}"
            )
            // MUTED until the headset route actually engages (see class doc):
            // while unconfirmed the track would sit on whatever the platform
            // picked first - often the speaker, under the full-volume copy.
            t.setVolume(0f)
            runCatching {
                t.addOnRoutingChangedListener({ router ->
                    // every event logged with its elapsed timestamp - the
                    // retest reads route engagement speed
                    val r = runCatching { router.routedDevice }.getOrNull()
                    Log.i(
                        TAG,
                        "$source: routing event after " +
                            "${SystemClock.elapsedRealtime() - startedAt}ms: " +
                            "type=${r?.type} name=${r?.productName}"
                    )
                    verifyRouting(router, "reroute")
                }, handler)
            }
            t.play()
            track = t
            intended = device
            confirmed = false
            misAt = 0L
            sameDeviceTicks = 0
            lastObserved = null
            Log.i(TAG, "$source: static loop started muted")
            handler.postDelayed(verifyTick, CONFIRM_POLL_MS)
        } catch (e: Exception) {
            Log.e(TAG, "$source: bluetooth copy failed to start", e)
            runCatching { t.release() }
            drop("track_start_failed")
        }
    }

    private fun drop(why: String) {
        val routed = track?.let { runCatching { it.routedDevice }.getOrNull() }
        Log.w(
            TAG,
            "$source: dropping bluetooth copy ($why): " +
                "routed type=${routed?.type} name=${routed?.productName} gain=$gain"
        )
        Telemetry.event(
            "bt_copy_drop",
            mapOf(
                "source" to source,
                "why" to why,
                "routedType" to (routed?.type ?: -1),
                "gain" to gain
            )
        )
        stop()
    }

    /**
     * The routing safety guard. Returns true while the copy may keep playing.
     * Called on a timer while ringing and on every routing-change event.
     */
    private fun verifyRouting(router: AudioRouting?, reason: String): Boolean {
        val t = track ?: return false
        val intendedDevice = intended ?: return false
        val routed = router?.routedDevice ?: runCatching { t.routedDevice }.getOrNull()
        return if (!confirmed) {
            confirmPhase(t, routed, intendedDevice, reason)
        } else {
            steadyPhase(t, routed, intendedDevice, reason)
        }
    }

    /**
     * Route-engagement phase: the copy is muted until the platform honours
     * the pin. Mis-route observations here are expected (BT output opens
     * take seconds) - re-pin and wait; only the grace decides the drop.
     */
    private fun confirmPhase(
        t: AudioTrack,
        routed: AudioDeviceInfo?,
        intendedDevice: AudioDeviceInfo,
        reason: String
    ): Boolean {
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        val observed = routed?.let { "${it.type}/${it.productName}" } ?: "none"
        if (observed != lastObserved) {
            Log.i(TAG, "$source: route observation after ${elapsed}ms ($reason): $observed")
            lastObserved = observed
        }
        return when {
            routed != null && sameDevice(routed, intendedDevice) -> {
                confirmed = true
                misAt = 0L
                t.setVolume(gain)
                Log.i(
                    TAG,
                    "$source: bluetooth copy CONFIRMED on type=${routed.type} " +
                        "name=${routed.productName} gain=$gain after ${elapsed}ms ($reason)"
                )
                Telemetry.event(
                    "bt_copy_routed",
                    mapOf(
                        "source" to source,
                        "deviceType" to routed.type,
                        "gain" to gain,
                        "delayMs" to elapsed
                    )
                )
                handler.removeCallbacks(verifyTick)
                handler.postDelayed(verifyTick, STEADY_POLL_MS)
                true
            }

            elapsed >= CONFIRM_GRACE_MS -> {
                // platform never moved the copy to the headset; nothing is
                // audible from this copy anyway - drop it
                drop("no_headset_route_after_${elapsed}ms_last_${observed.replace('/', '_')}")
                false
            }

            routed != null -> {
                // still on the wrong device (usually the speaker): re-assert
                // the pin and give the A2DP/LE output time to open
                runCatching { t.setPreferredDevice(intendedDevice) }
                true
            }

            else -> true // nothing reported yet
        }
    }

    /** Confirmed phase: reroute away → mute first, re-pin, recover or drop. */
    private fun steadyPhase(
        t: AudioTrack,
        routed: AudioDeviceInfo?,
        intendedDevice: AudioDeviceInfo,
        reason: String
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (routed != null && sameDevice(routed, intendedDevice)) {
            if (misAt != 0L) {
                Log.i(
                    TAG,
                    "$source: bluetooth copy back on type=${routed.type} " +
                        "name=${routed.productName} after ${now - misAt}ms; unmuting ($reason)"
                )
                misAt = 0L
                sameDeviceTicks = 0
                t.setVolume(gain)
            }
            // headset gone mid-ring (listener often fires first; this is the net)
            if (findBluetoothOutput(audioManager(context)) == null) {
                drop("bluetooth_device_gone")
                return false
            }
            // both players on the SAME device doubles the volume there;
            // graced so the speaker copy's brief start-up mis-route window
            // (AudioDeviceHelper re-pins within ~0.4 s) does not trip it
            val speakerDevice = runCatching { speakerRouted?.invoke() }.getOrNull()
            if (speakerDevice != null && sameDevice(speakerDevice, routed)) {
                if (sameDeviceTicks == 0) firstSameDeviceAt = now
                sameDeviceTicks++
                if (sameDeviceTicks >= SAME_DEVICE_TICKS &&
                    now - firstSameDeviceAt >= SAME_DEVICE_GRACE_MS
                ) {
                    drop("same_device_as_speaker_type_${speakerDevice.type}")
                    return false
                }
            } else {
                sameDeviceTicks = 0
            }
            return true
        }
        // rerouted away from the headset (speaker, wired, wrong BT): mute
        // FIRST so the speaker device can never carry two audible copies,
        // then re-pin and either recover or drop
        if (misAt == 0L) {
            misAt = now
            runCatching { t.setVolume(0f) }
            Log.w(
                TAG,
                "$source: rerouted to type=${routed?.type} " +
                    "name=${routed?.productName}; muted, re-pinning ($reason)"
            )
        }
        runCatching { t.setPreferredDevice(intendedDevice) }
        val speakerDevice = runCatching { speakerRouted?.invoke() }.getOrNull()
        if (routed != null && speakerDevice != null && sameDevice(speakerDevice, routed) &&
            now - misAt >= SAME_DEVICE_GRACE_MS
        ) {
            drop("same_device_as_speaker_type_${speakerDevice.type}")
            return false
        }
        if (now - misAt >= RECONFIRM_GRACE_MS) {
            drop("rerouted_type_${routed?.type ?: -1}_for_${now - misAt}ms")
            return false
        }
        return true
    }

    /** Slow steady-state tick: keeps the disconnect / same-device checks alive. */
    private val verifyTick = object : Runnable {
        override fun run() {
            if (track == null) return
            if (verifyRouting(null, "tick")) handler.postDelayed(this, STEADY_POLL_MS)
        }
    }

    companion object {
        private const val TAG = "ClockRinger"

        /** Poll cadence while waiting for the first confirmed route. */
        private const val CONFIRM_POLL_MS = 50L

        /** Tick cadence once the route is confirmed (disconnect / same-device net). */
        private const val STEADY_POLL_MS = 2_000L

        /**
         * How long the muted copy waits for the headset route to engage.
         * The v40 MediaPlayer probe showed the route NEVER engaging in 6 s
         * on the Pixel 8a; AudioTrack gets the same window before the drop.
         */
        private const val CONFIRM_GRACE_MS = 5_000L

        /** A confirmed copy rerouted away recovers or drops within this long. */
        private const val RECONFIRM_GRACE_MS = 3_000L

        /** Same-device observations before the copy is dropped… */
        private const val SAME_DEVICE_TICKS = 2

        /** …spread over at least this long (ignores reroute bursts). */
        private const val SAME_DEVICE_GRACE_MS = 2_000L

        /** MediaCodec dequeue timeout, µs (tight loop; also checks `stopped`). */
        private const val DECODE_POLL_US = 10_000L

        /** Static-buffer cap: ~6 min of 44.1 kHz stereo 16-bit. */
        private const val MAX_PCM_BYTES = 64 * 1024 * 1024

        /**
         * Compressed-source cap for the ContentResolver read. Ringtone files
         * are KBs to low MBs; a bigger "ringtone" would hang the read anyway.
         */
        private const val MAX_SOURCE_BYTES = 32 * 1024 * 1024

        /** Shared single-thread decoder (ringer instances are rebuilt per ring). */
        private val DECODER: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ClockRinger-decode").apply { isDaemon = true }
        }

        /** Broadcast action (e2e builds only): decode-probe a content URI. */
        const val ACTION_DECODE_PROBE = "com.bnyro.clock.DECODE_PROBE"
        const val EXTRA_DECODE_URI = "uri"

        /** Decoded PCM, always 16-bit (float decoder output is converted). */
        class PcmData internal constructor(
            val bytes: ByteArray,
            val sampleRate: Int,
            val channelCount: Int,
            val decodeMs: Long
        )

        /**
         * E2E-only probe: run the decoder against a real URI and log the
         * result, so the AVD scenario can verify the exact URI shapes the
         * real device uses (settings aliases, media store) without Bluetooth.
         * Registered from App.onCreate when BuildConfig.E2E is set; a missing
         * "uri" extra probes the default alarm sound, which is exactly the
         * content://settings/system/alarm_alert alias that failed on v41.
         */
        fun decodeProbeReceiver(context: Context): BroadcastReceiver =
            object : BroadcastReceiver() {
                override fun onReceive(recv: Context?, intent: Intent?) {
                    val uriStr = intent?.getStringExtra(EXTRA_DECODE_URI)
                        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM).toString()
                    DECODER.submit {
                        try {
                            val pcm = decodePcm(context, uriStr.toUri(), AtomicBoolean(false))
                            Log.i(
                                TAG,
                                "decode probe ok: scheme=${uriStr.toUri().scheme ?: "?"}:// " +
                                    "pcm=${pcm.bytes.size}B ${pcm.sampleRate}Hz " +
                                    "${pcm.channelCount}ch ${pcm.decodeMs}ms"
                            )
                        } catch (e: Exception) {
                            Log.e(TAG, "decode probe FAILED for $uriStr", e)
                        }
                    }
                }
            }

        /**
         * Decode the sound [uri] to one 16-bit PCM buffer for the static-loop
         * AudioTrack. See the v42 note in the class doc for why the source is
         * buffered through the ContentResolver. A [MAX_PCM_BYTES] cap bounds
         * memory; float decoder output is normalized to 16-bit.
         */
        fun decodePcm(context: Context, uri: Uri, stopped: AtomicBoolean): PcmData {
            val beganAt = SystemClock.elapsedRealtime()
            val actual = resolveReadable(context, uri)
            if (actual != uri) {
                Log.i(TAG, "decode: settings alias ${uri.lastPathSegment} resolved to $actual")
            }
            val raw = readSourceBounded(context.contentResolver, actual)
            val dataSource = object : MediaDataSource() {
                override fun readAt(
                    position: Long,
                    buffer: ByteArray,
                    offset: Int,
                    size: Int
                ): Int {
                    if (position >= raw.size) return -1
                    val p = position.toInt()
                    val n = minOf(size, raw.size - p)
                    System.arraycopy(raw, p, buffer, offset, n)
                    return n
                }

                override fun getSize(): Long = raw.size.toLong()

                override fun close() {}
            }
            val extractor = MediaExtractor()
            extractor.setDataSource(dataSource)
            var format: MediaFormat? = null
            var mime: String? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/") && f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    format = f
                    mime = m
                    extractor.selectTrack(i)
                    break
                }
            }
            if (format == null || mime == null) {
                extractor.release()
                throw IOException("no audio track in $uri")
            }
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = if (Build.VERSION.SDK_INT >= 24) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
            val codec = MediaCodec.createDecoderByType(mime)
            val out = ByteArrayOutputStream(1 shl 20)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inEos = false
                var outEos = false
                while (!outEos) {
                    if (stopped.get()) throw IOException("decode cancelled")
                    if (!inEos) {
                        val inIdx = codec.dequeueInputBuffer(DECODE_POLL_US)
                        if (inIdx >= 0) {
                            val buf = codec.getInputBuffer(inIdx)
                                ?: throw IOException("no input buffer")
                            val sampleSize = extractor.readSampleData(buf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inEos = true
                            } else {
                                codec.queueInputBuffer(
                                    inIdx, 0, sampleSize, extractor.sampleTime, 0
                                )
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, DECODE_POLL_US)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = codec.outputFormat
                            sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channelCount = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            if (Build.VERSION.SDK_INT >= 24) {
                                pcmEncoding =
                                    f.getInteger(MediaFormat.KEY_PCM_ENCODING, pcmEncoding)
                            }
                        }

                        outIdx >= 0 -> {
                            val buf = codec.getOutputBuffer(outIdx)
                                ?: throw IOException("no output buffer")
                            val size = info.size
                            if (size > 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + size)
                                when (pcmEncoding) {
                                    AudioFormat.ENCODING_PCM_16BIT -> {
                                        val chunk = ByteArray(size)
                                        buf.get(chunk)
                                        out.write(chunk)
                                    }

                                    AudioFormat.ENCODING_PCM_FLOAT -> {
                                        // normalize decoder float output to 16-bit
                                        val floats = size / 4
                                        val fb = buf.asFloatBuffer()
                                        val chunk = ByteArray(floats * 2)
                                        for (i in 0 until floats) {
                                            val v = (fb.get(i) * 32767f).toInt()
                                                .coerceIn(
                                                    Short.MIN_VALUE.toInt(),
                                                    Short.MAX_VALUE.toInt()
                                                )
                                            chunk[2 * i] = (v and 0xff).toByte()
                                            chunk[2 * i + 1] = ((v shr 8) and 0xff).toByte()
                                        }
                                        out.write(chunk)
                                    }

                                    else -> throw IOException(
                                        "unsupported pcm encoding $pcmEncoding"
                                    )
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outEos = true
                            }
                            if (out.size() > MAX_PCM_BYTES) {
                                throw IOException("pcm too large: ${out.size()} bytes")
                            }
                        }
                    }
                }
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
                extractor.release()
            }
            if (out.size() == 0) throw IOException("decoder produced no pcm")
            return PcmData(
                out.toByteArray(),
                sampleRate,
                channelCount,
                SystemClock.elapsedRealtime() - beganAt
            )
        }

        /**
         * Settings-provider ringtone aliases (`content://settings/system/
         * alarm_alert`, notification_sound, ringtone) REFUSE direct stream
         * access on modern Android - openInputStream throws
         * "Direct file access no longer supported; ringtone playback is
         * available through android.media.Ringtone" (v42 AVD probe). The
         * speaker MediaPlayer only plays them because its context-setData
         * path falls back to handing the raw URI to the system media server.
         * The app-side equivalent is to resolve the alias to the ringtone
         * URI it points at, the way RingtoneManager does.
         */
        fun resolveReadable(context: Context, uri: Uri): Uri {
            if (uri.scheme != "content" || uri.host != "settings") return uri
            val type = when (uri.lastPathSegment) {
                "alarm_alert" -> RingtoneManager.TYPE_ALARM
                "notification_sound" -> RingtoneManager.TYPE_NOTIFICATION
                "ringtone" -> RingtoneManager.TYPE_RINGTONE
                else -> return uri
            }
            return runCatching { RingtoneManager.getActualDefaultRingtoneUri(context, type) }
                .getOrNull()
                ?: uri // fall back to the original; the read will name the error
        }

        /** Read the whole source through the ContentResolver, bounded. */
        private fun readSourceBounded(
            resolver: android.content.ContentResolver,
            uri: Uri
        ): ByteArray {
            resolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream(256 * 1024)
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_SOURCE_BYTES) {
                        throw IOException("source larger than $MAX_SOURCE_BYTES bytes")
                    }
                }
                return out.toByteArray()
            } ?: throw IOException("null stream for $uri")
        }

        fun audioManager(context: Context): AudioManager =
            context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        /**
         * The connected Bluetooth output device the copy is intended for
         * (A2DP / LE headset / LE speaker; SCO excluded - see
         * [BluetoothRouting.isBluetoothOutput]). Null when none connected.
         */
        fun findBluetoothOutput(audioManager: AudioManager): AudioDeviceInfo? =
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { BluetoothRouting.isBluetoothOutput(it.type) }

        /** Type+address device identity (AudioDeviceInfo has no value equality). */
        fun sameDevice(a: AudioDeviceInfo, b: AudioDeviceInfo): Boolean =
            a.type == b.type && a.address == b.address

        /** Headset-copy gain from the "Bluetooth volume" slider pref (0..100%). */
        fun gainFromPrefs(context: Context): Float =
            BluetoothRouting.gainFromPercent(
                Preferences.instance.getInt(
                    Preferences.bluetoothVolumeKey,
                    DEFAULT_BLUETOOTH_VOLUME_PERCENT
                )
            )

        const val DEFAULT_BLUETOOTH_VOLUME_PERCENT = 20
    }
}
