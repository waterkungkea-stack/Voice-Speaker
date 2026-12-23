package com.walter.teachvoice

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * TeachVoice: one big button sends your voice from the microphone to a paired Bluetooth speaker.
 * The audio work is done by VoiceService, so it also runs while the screen is off.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var txtStatus: TextView
    private lateinit var btnVoice: Button
    private lateinit var btnBluetooth: Button
    private lateinit var spDevices: Spinner
    private lateinit var levelBar: ProgressBar
    private lateinit var seekGain: SeekBar
    private lateinit var txtGain: TextView
    private lateinit var cbNoise: CheckBox
    private lateinit var cbAgc: CheckBox
    private lateinit var cbLowDelay: CheckBox
    private lateinit var cbAec: CheckBox
    private lateinit var seekGate: SeekBar
    private lateinit var txtGate: TextView

    private lateinit var audioManager: AudioManager
    private lateinit var prefs: SharedPreferences
    private val ui = Handler(Looper.getMainLooper())

    private var devices: List<AudioDeviceInfo> = emptyList()
    private var startingUntil = 0L

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.RECORD_AUDIO] == true) {
                startVoice()
            } else {
                Toast.makeText(this, "Microphone permission is needed to send your voice.", Toast.LENGTH_LONG).show()
            }
        }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            updateUi()
            ui.postDelayed(this, 200)
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        prefs = getSharedPreferences("teachvoice", MODE_PRIVATE)

        txtStatus = findViewById(R.id.txtStatus)
        btnVoice = findViewById(R.id.btnVoice)
        btnBluetooth = findViewById(R.id.btnBluetooth)
        spDevices = findViewById(R.id.spDevices)
        levelBar = findViewById(R.id.levelBar)
        seekGain = findViewById(R.id.seekGain)
        txtGain = findViewById(R.id.txtGain)
        cbNoise = findViewById(R.id.cbNoise)
        cbAgc = findViewById(R.id.cbAgc)
        cbLowDelay = findViewById(R.id.cbLowDelay)
        cbAec = findViewById(R.id.cbAec)
        seekGate = findViewById(R.id.seekGate)
        txtGate = findViewById(R.id.txtGate)

        seekGain.progress = prefs.getInt("gain", 5)
        cbNoise.isChecked = prefs.getBoolean("noise", true)
        cbAgc.isChecked = prefs.getBoolean("agc2", false)
        cbLowDelay.isChecked = prefs.getBoolean("lowdelay", true)
        cbAec.isChecked = prefs.getBoolean("aec", false)
        seekGate.progress = prefs.getInt("gate", 5)
        applyGainFromSeekBar()
        applyGateFromSeekBar()

        seekGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                applyGainFromSeekBar()
                prefs.edit().putInt("gain", progress).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        cbNoise.setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("noise", checked).apply() }
        cbAgc.setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("agc2", checked).apply() }
        cbLowDelay.setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("lowdelay", checked).apply() }
        cbAec.setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean("aec", checked).apply() }
        seekGate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                applyGateFromSeekBar()
                prefs.edit().putInt("gate", progress).apply()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        btnBluetooth.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (e: Exception) {
                Toast.makeText(this, "Open Bluetooth in your phone settings.", Toast.LENGTH_LONG).show()
            }
        }

        btnVoice.setOnClickListener {
            if (VoiceService.running) stopVoice() else requestStart()
        }

        spDevices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                devices.getOrNull(position)?.let { prefs.edit().putString("device", it.productName.toString()).apply() }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    override fun onStart() {
        super.onStart()
        audioManager.registerAudioDeviceCallback(deviceCallback, ui)
        refreshDevices()
    }

    override fun onStop() {
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshDevices()
        ui.post(poll)
    }

    override fun onPause() {
        ui.removeCallbacks(poll)
        super.onPause()
    }

    // ------------------------------------------------------------------ Bluetooth speakers

    private fun isBluetoothSpeaker(d: AudioDeviceInfo): Boolean = when (d.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> true          // normal Bluetooth speaker or headphones
        26, 27, 30 -> Build.VERSION.SDK_INT >= 31             // Bluetooth LE headset, speaker, broadcast
        else -> false
    }

    private fun refreshDevices() {
        val found = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter { isBluetoothSpeaker(it) }
        val sameList = found.map { it.id } == devices.map { it.id }
        if (sameList) return

        val previousId = devices.getOrNull(spDevices.selectedItemPosition)?.id
        val savedName = prefs.getString("device", null)
        devices = found
        val names = found.map { it.productName.toString().ifBlank { "Bluetooth speaker" } }
        spDevices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        val keep = found.indexOfFirst { it.id == previousId }
        val saved = found.indexOfFirst { it.productName.toString() == savedName }
        val index = if (keep >= 0) keep else if (saved >= 0) saved else 0
        if (found.isNotEmpty()) spDevices.setSelection(index)
    }

    // ------------------------------------------------------------------ start / stop

    private fun applyGainFromSeekBar() {
        val g = 1.0f + seekGain.progress / 10f      // 1.0x to 4.0x
        VoiceService.gain = g
        txtGain.text = String.format("%.1fx", g)
    }

    private fun applyGateFromSeekBar() {
        VoiceService.gate = seekGate.progress
        txtGate.text = if (seekGate.progress == 0) "Off" else seekGate.progress.toString()
    }

    private fun requestStart() {
        if (devices.isEmpty()) {
            Toast.makeText(this, "Connect a Bluetooth speaker first.", Toast.LENGTH_LONG).show()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startVoice()
        } else {
            val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
            permLauncher.launch(wanted.toTypedArray())
        }
    }

    private fun startVoice() {
        val device = devices.getOrNull(spDevices.selectedItemPosition) ?: return
        applyGainFromSeekBar()
        applyGateFromSeekBar()
        VoiceService.lastError = null
        val intent = Intent(this, VoiceService::class.java)
            .setAction(VoiceService.ACTION_START)
            .putExtra(VoiceService.EXTRA_DEVICE_ID, device.id)
            .putExtra(VoiceService.EXTRA_NOISE, cbNoise.isChecked)
            .putExtra(VoiceService.EXTRA_AGC, cbAgc.isChecked)
            .putExtra(VoiceService.EXTRA_AEC, cbAec.isChecked)
            .putExtra(VoiceService.EXTRA_LOW_DELAY, cbLowDelay.isChecked)
        startingUntil = SystemClock.elapsedRealtime() + 3000
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopVoice() {
        startingUntil = 0L
        startService(Intent(this, VoiceService::class.java).setAction(VoiceService.ACTION_STOP))
    }

    // ------------------------------------------------------------------ screen

    private fun updateUi() {
        val running = VoiceService.running
        val starting = !running && SystemClock.elapsedRealtime() < startingUntil
        if (running) startingUntil = 0L

        when {
            running -> {
                btnVoice.text = "VOICE ON\ntap to stop"
                btnVoice.setBackgroundColor(Color.parseColor("#2E7D32"))
            }
            starting -> {
                btnVoice.text = "Starting..."
                btnVoice.setBackgroundColor(Color.parseColor("#F9A825"))
            }
            else -> {
                btnVoice.text = "VOICE OFF\ntap to start"
                btnVoice.setBackgroundColor(Color.parseColor("#B71C1C"))
            }
        }

        val name = devices.getOrNull(spDevices.selectedItemPosition)?.productName?.toString().orEmpty()
        txtStatus.text = when {
            running -> "Sending your voice to $name.\nMicrophone: ${VoiceService.micName}"
            starting -> "Starting..."
            VoiceService.lastError != null -> VoiceService.lastError
            devices.isEmpty() ->
                "No Bluetooth speaker connected. Pair the speaker in Bluetooth settings, switch it on, then come back."
            else -> "Ready. Tap the big button to send your voice to $name."
        }

        levelBar.progress = if (running) (VoiceService.level * 100).toInt() else 0
        spDevices.isEnabled = !running
        cbNoise.isEnabled = !running
        cbAgc.isEnabled = !running
        cbLowDelay.isEnabled = !running
        cbAec.isEnabled = !running
        btnVoice.isEnabled = running || starting || devices.isNotEmpty()
    }
}
