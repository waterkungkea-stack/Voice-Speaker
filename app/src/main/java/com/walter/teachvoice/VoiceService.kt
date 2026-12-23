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
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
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
        const val SAMPLE_RATE = 48000

        private const val CHANNEL_ID = "teachvoice_voice"
        private const val NOTIFICATION_ID = 17

        // shared with the screen (read every 200 ms)
        @Volatile var running = false
        @Volatile var gain = 1.5f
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                goForeground()
                val ok = startEngine(
                    intent.getIntExtra(EXTRA_DEVICE_ID, -1),
                    intent.getBooleanExtra(EXTRA_NOISE, true),
                    intent.getBooleanExtra(EXTRA_AGC, false)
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

    private fun startEngine(deviceId: Int, noise: Boolean, agc: Boolean): Boolean {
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

        val t = Thread({ runAudio(am, target, noise, agc) }, "TeachVoiceAudio")
        t.priority = Thread.MAX_PRIORITY
        worker = t
        t.start()
        return true
    }

    private fun runAudio(am: AudioManager, target: AudioDeviceInfo, noise: Boolean, agc: Boolean) {
        var rec: AudioRecord? = null
        var track: AudioTrack? = null
        var noiseFx: NoiseSuppressor? = null
        var agcFx: AutomaticGainControl? = null
        try {
            val frame = SAMPLE_RATE / 50                       // 20 ms of sound = 960 samples
            val inMin = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (inMin <= 0) throw IllegalStateException("This phone cannot record at this quality.")
            rec = AudioRecord(
                MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                max(inMin * 2, frame * 2 * 4)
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
                .setBufferSizeInBytes(max(outMin * 2, frame * 2 * 6))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (!track.setPreferredDevice(target)) {
                throw IllegalStateException("Could not send the sound to the Bluetooth speaker.")
            }

            track.play()
            rec.startRecording()

            val buf = ShortArray(frame)
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) throw IllegalStateException("Microphone error ($n).")
                if (n == 0) continue
                applyGain(buf, n)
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
            try { track?.pause() } catch (e: Exception) { }
            try { track?.flush() } catch (e: Exception) { }
            try { track?.release() } catch (e: Exception) { }
            ui.post { afterWorker() }
        }
    }

    /** Voice boost with a soft limiter, so loud speech is rounded off instead of crackling. */
    private fun applyGain(buf: ShortArray, n: Int) {
        val g = gain
        var peak = 0f
        for (i in 0 until n) {
            var x = buf[i] / 32768f * g
            val ax = abs(x)
            if (ax > peak) peak = ax
            if (ax > 0.8f) {
                val limited = 0.8f + 0.2f * tanh((ax - 0.8f) / 0.2f)
                x = if (x < 0f) -limited else limited
            }
            val v = (x * 32767f).toInt()
            buf[i] = min(32767, max(-32768, v)).toShort()
        }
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
