package com.walter.teachvoice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Takes the voice from the microphone and plays it only on the chosen Bluetooth speaker.
 * Runs as a foreground service so it keeps working with the screen off.
 *
 * Sound path: microphone (48 kHz, 16 bit) -> boost + soft limiter -> AudioTrack routed to the
 * Bluetooth media (A2DP) output. A2DP is the high quality profile; the phone-call profile is never used.
 */
class VoiceService : Service() {

    companion object {
        const val ACTION_START = "com.walter.teachvoice.START"
        const val ACTION_STOP = "com.walter.teachvoice.STOP"
        const val EXTRA_DEVICE_ID = "device_id"
        const val EXTRA_NOISE = "noise_reduction"
        const val EXTRA_AGC = "auto_volume"
        const val EXTRA_AEC = "echo_canceller"
        const val EXTRA_LOW_DELAY = "low_delay"
        const val SAMPLE_RATE = 48000
        private const val HP_COEF = 0.9845f   // 120 Hz high-pass: removes rumble and booming feedback

        private const val CHANNEL_ID = "teachvoice_voice"
        private const val NOTIFICATION_ID = 17

        // shared with the screen (read every 200 ms)
        @Volatile var running = false
        @Volatile var gain = 1.5f
        @Volatile var gate = 5            // echo guard 0 (off) to 10 (strongest)
        @Volatile var level = 0f
        @Volatile var lastError: String? = null
        @Volatile var micName = ""
    }

    private val ui = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var deviceCallback: AudioDeviceCallback? = null

    @Volatile
    private var targetDeviceId = -1

    // sound-processing state, used only by the audio thread
    private var hpPrevIn = 0f
    private var hpPrevOut = 0f
    private var gateGain = 1f
    private var gateOpen = true
    private var holdSamples = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                goForeground()
                val ok = startEngine(
                    intent.getIntExtra(EXTRA_DEVICE_ID, -1),
                    intent.getBooleanExtra(EXTRA_NOISE, true),
                    intent.getBooleanExtra(EXTRA_AGC, false),
                    intent.getBooleanExtra(EXTRA_AEC, false),
                    intent.getBooleanExtra(EXTRA_LOW_DELAY, true)
                )
                if (!ok) shutDown()
            }
            ACTION_STOP -> {
                running = false
                if (worker == null) shutDown()   // otherwise the audio thread shuts the service down
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        try {
            worker?.join(1000)
        } catch (e: InterruptedException) {
            // ignore
        }
        releaseExtras()
        level = 0f
        super.onDestroy()
    }

    // ------------------------------------------------------------------ notification

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Voice to speaker", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, VoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop voice", stop
        ).build()
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("TeachVoice is ON")
            .setContentText("Your voice is going to the Bluetooth speaker")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(stopAction)
            .build()
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    }

    private fun shutDown() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            // already stopped
        }
        stopSelf()
    }

    // ------------------------------------------------------------------ engine

    private fun startEngine(deviceId: Int, noise: Boolean, agc: Boolean, aec: Boolean, lowDelay: Boolean): Boolean {
        if (running) return true
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val target = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.id == deviceId }
        if (target == null) {
            lastError = "The Bluetooth speaker is not connected."
            return false
        }
        targetDeviceId = deviceId
        lastError = null
        level = 0f
        running = true

        // If the speaker disconnects, stop at once. Otherwise Android would play the voice on the
        // phone's own speaker, right next to the microphone, and it would squeal.
        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                if (removedDevices?.any { it.id == targetDeviceId } == true) {
                    lastError = "The Bluetooth speaker disconnected, so the voice was stopped."
                    running = false
                }
            }
        }
        am.registerAudioDeviceCallback(cb, ui)
        deviceCallback = cb

        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TeachVoice:audio")
            wl.setReferenceCounted(false)
            wl.acquire(6 * 60 * 60 * 1000L)
            wakeLock = wl
        } catch (e: Exception) {
            // not essential
        }

        val t = Thread({ runAudio(am, target, noise, agc, aec, lowDelay) }, "TeachVoiceAudio")
        t.priority = Thread.MAX_PRIORITY
        worker = t
        t.start()
        return true
    }

    private fun runAudio(
        am: AudioManager, target: AudioDeviceInfo,
        noise: Boolean, agc: Boolean, aec: Boolean, lowDelay: Boolean
    ) {
        var rec: AudioRecord? = null
        var track: AudioTrack? = null
        var noiseFx: NoiseSuppressor? = null
        var agcFx: AutomaticGainControl? = null
        var aecFx: AcousticEchoCanceler? = null
        hpPrevIn = 0f
        hpPrevOut = 0f
        gateGain = 1f
        gateOpen = true
        holdSamples = 0
        try {
            val frame = SAMPLE_RATE / 50                       // 20 ms of sound = 960 samples
            val inMin = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (inMin <= 0) throw IllegalStateException("This phone cannot record at this quality.")
            rec = AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                if (lowDelay) max(inMin, frame * 2 * 2) else max(inMin * 2, frame * 2 * 4)
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("The microphone could not start. Is another app using it?")
            }

            // Best microphone first: USB or wired headset, then the phone's own microphone.
            // A Bluetooth headset microphone is never used (it sounds like a phone call).
            val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            val headsetMic = inputs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
            }
            val builtIn = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            val mic = headsetMic ?: builtIn
            if (mic != null) rec.setPreferredDevice(mic)
            micName = if (headsetMic != null) "Headset or USB microphone" else "Phone microphone"

            if (noise && NoiseSuppressor.isAvailable()) {
                noiseFx = NoiseSuppressor.create(rec.audioSessionId)
                noiseFx?.setEnabled(true)
            }
            if (agc && AutomaticGainControl.isAvailable()) {
                agcFx = AutomaticGainControl.create(rec.audioSessionId)
                agcFx?.setEnabled(true)
            }
            if (aec && AcousticEchoCanceler.isAvailable()) {
                aecFx = AcousticEchoCanceler.create(rec.audioSessionId)
                aecFx?.setEnabled(true)
            }

            val outMin = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (outMin <= 0) throw IllegalStateException("This phone cannot play at this quality.")
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(
                    if (lowDelay) max(outMin, frame * 2 * 3) else max(outMin * 2, frame * 2 * 8)
                )
                .setPerformanceMode(
                    if (lowDelay) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (!track.setPreferredDevice(target)) {
                throw IllegalStateException("Could not send the sound to the Bluetooth speaker.")
            }

            track.play()
            rec.startRecording()

            val buf = ShortArray(frame)
            val tmp = FloatArray(frame)
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) throw IllegalStateException("Microphone error ($n).")
                if (n == 0) continue
                process(buf, n, tmp)
                val w = track.write(buf, 0, n)
                if (w < 0) throw IllegalStateException("Speaker error ($w).")
            }
        } catch (e: Exception) {
            lastError = e.message ?: "Audio error"
        } finally {
            running = false
            level = 0f
            try { rec?.stop() } catch (e: Exception) { }
            try { rec?.release() } catch (e: Exception) { }
            try { noiseFx?.release() } catch (e: Exception) { }
            try { agcFx?.release() } catch (e: Exception) { }
            try { aecFx?.release() } catch (e: Exception) { }
            try { track?.pause() } catch (e: Exception) { }
            try { track?.flush() } catch (e: Exception) { }
            try { track?.release() } catch (e: Exception) { }
            ui.post { afterWorker() }
        }
    }

    /**
     * 1. 120 Hz high-pass filter (removes low rumble that feeds back easily)
     * 2. echo guard: when you are not speaking, the microphone is muted, so the room and the speaker
     *    sound cannot loop back. It opens within 2 ms when you speak and stays open 0.2 s after.
     * 3. voice boost with a soft limiter, so loud speech is rounded off instead of crackling.
     */
    private fun process(buf: ShortArray, n: Int, tmp: FloatArray) {
        var sumSq = 0.0
        for (i in 0 until n) {
            val x = buf[i] / 32768f
            val y = HP_COEF * (hpPrevOut + x - hpPrevIn)
            hpPrevIn = x
            hpPrevOut = y
            tmp[i] = y
            sumSq += (y * y).toDouble()
        }
        val rms = sqrt(sumSq / n).toFloat()

        val guard = gate
        if (guard <= 0) {
            gateOpen = true
        } else {
            val threshold = 10f.pow((-60f + guard * 3f) / 20f)      // -57 dB ... -30 dB
            if (rms > threshold) {
                gateOpen = true
                holdSamples = SAMPLE_RATE / 5
            } else {
                holdSamples -= n
                if (holdSamples <= 0) gateOpen = false
            }
        }
        val target = if (gateOpen) 1f else 0f
        val coef = if (target > gateGain) 0.0104f else 0.00035f     // open in ~2 ms, close in ~60 ms

        val g = gain
        var peak = 0f
        var gg = gateGain
        for (i in 0 until n) {
            gg += (target - gg) * coef
            var x = tmp[i] * gg * g
            val ax = abs(x)
            if (ax > peak) peak = ax
            if (ax > 0.8f) {
                val limited = 0.8f + 0.2f * tanh((ax - 0.8f) / 0.2f)
                x = if (x < 0f) -limited else limited
            }
            val v = (x * 32767f).toInt()
            buf[i] = min(32767, max(-32768, v)).toShort()
        }
        gateGain = gg
        level = min(peak, 1f)
    }

    private fun afterWorker() {
        worker = null
        releaseExtras()
        shutDown()
    }

    private fun releaseExtras() {
        try {
            val am = getSystemService(AUDIO_SERVICE) as AudioManager
            deviceCallback?.let { am.unregisterAudioDeviceCallback(it) }
        } catch (e: Exception) {
            // ignore
        }
        deviceCallback = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
            // ignore
        }
        wakeLock = null
    }
}
