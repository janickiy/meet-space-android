package com.meetspace.core.media

import android.content.Context
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper

/** Android dispatches focus events on the main looper, independently of the call actor. */
internal class CallFocusCallbacks(private val onLost: () -> Unit) {
    @Volatile private var active: AudioManager.OnAudioFocusChangeListener? = null

    fun open(): AudioManager.OnAudioFocusChangeListener = object : AudioManager.OnAudioFocusChangeListener {
        override fun onAudioFocusChange(change: Int) {
            if (active === this && change < 0) onLost()
        }
    }.also { active = it }

    fun close() { active = null }
}

/** Own at most one SCO request. The system's routing flag alone does not imply ownership. */
internal class LegacySco(private val start: () -> Unit, private val stop: () -> Unit) {
    private var requested = false

    fun request(enable: Boolean) {
        if (requested == enable) return
        if (enable) {
            start()
            requested = true
        } else {
            requested = false
            stop()
        }
    }
}

@Suppress("DEPRECATION")
internal class CallAudio(private val context: Context, private val onChanged: (List<AudioRoute>) -> Unit, onFocusLost: () -> Unit) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val callbacks = CallFocusCallbacks(onFocusLost)
    @Volatile private var focus: AudioFocusRequest? = null
    private val sco = LegacySco({ manager.startBluetoothSco() }, { manager.stopBluetoothSco() })
    private var previousSco = false
    private var legacyRouteChanged = false
    private var previousMode = AudioManager.MODE_NORMAL
    private var previousSpeaker = false
    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refresh()
    }
    private val communicationListener = if (Build.VERSION.SDK_INT >= 31) AudioManager.OnCommunicationDeviceChangedListener { refresh() } else null
    fun start() {
        if (focus != null) return
        previousMode = manager.mode
        if (Build.VERSION.SDK_INT < 31) {
            previousSpeaker = manager.isSpeakerphoneOn
            previousSco = manager.isBluetoothScoOn
        }
        try {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener(callbacks.open(), handler).build()
            check(manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "Аудиофокус недоступен" }
            focus = request
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            manager.registerAudioDeviceCallback(callback, handler)
            if (Build.VERSION.SDK_INT >= 31) manager.addOnCommunicationDeviceChangedListener(context.mainExecutor, communicationListener!!)
            refresh()
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    fun refresh() {
        val request = focus ?: return
        val routes = runCatching {
            val devices = if (Build.VERSION.SDK_INT >= 31) manager.availableCommunicationDevices else manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
            val selected = when {
                Build.VERSION.SDK_INT >= 31 -> manager.communicationDevice?.id
                manager.isBluetoothScoOn -> devices.singleOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }?.id
                manager.isSpeakerphoneOn -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.id
                else -> null
            }
            devices.mapNotNull { device ->
                val name = when (device.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Динамик"
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Телефон"
                    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "Гарнитура"
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> "Bluetooth"
                    else -> null
                } ?: return@mapNotNull null
                AudioRoute(device.id, name, selected == device.id)
            }
        }.getOrDefault(emptyList())
        if (focus === request) onChanged(routes)
    }
    fun select(id: Int): Boolean = runCatching {
        if (focus == null) return false
        if (Build.VERSION.SDK_INT >= 31) {
            val device = manager.availableCommunicationDevices.firstOrNull { it.id == id } ?: return false
            manager.setCommunicationDevice(device).also { refresh() }
        } else {
            val device = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.id == id } ?: return false
            selectLegacy(device.type)
            refresh(); true
        }
    }.getOrDefault(false)
    private fun selectLegacy(type: Int?) {
        legacyRouteChanged = true
        val bluetooth = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        manager.isSpeakerphoneOn = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        sco.request(bluetooth)
        manager.isBluetoothScoOn = bluetooth
    }

    fun useDefault() {
        if (focus == null) return
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) manager.clearCommunicationDevice()
            else selectLegacy(null)
        }
        refresh()
    }
    fun close() {
        callbacks.close()
        val request = focus ?: return
        focus = null
        runCatching { manager.unregisterAudioDeviceCallback(callback) }
        if (Build.VERSION.SDK_INT >= 31) runCatching { manager.removeOnCommunicationDeviceChangedListener(communicationListener!!) }
        // Route restoration may be rejected independently of releasing our focus request.
        if (Build.VERSION.SDK_INT >= 31) runCatching { manager.clearCommunicationDevice() }
        else if (legacyRouteChanged) {
            legacyRouteChanged = false
            runCatching { sco.request(false) }
            runCatching { manager.isBluetoothScoOn = previousSco }
            runCatching { manager.isSpeakerphoneOn = previousSpeaker }
        }
        runCatching { manager.mode = previousMode }
        runCatching { manager.abandonAudioFocusRequest(request) }
        onChanged(emptyList())
    }
}
