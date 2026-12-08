package com.example.controller

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.data.local.AppDatabase
import com.example.data.local.TvTokenStore
import com.example.data.model.ConnectionState
import com.example.data.model.DeviceType
import com.example.data.model.RemoteKey
import com.example.data.model.hasSameControlEndpoint
import com.example.data.model.TvDeviceEntity
import com.example.data.repository.TvDeviceRepository
import com.example.network.PowerOnResult
import com.example.network.TvScanner
import com.example.network.WakeOnLan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/** One authorized transport shared by every screen and the notification service. */
class RemoteSession private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val database = AppDatabase.getInstance(context)
    internal val repository = TvDeviceRepository(database.tvDeviceDao())
    internal val apps = com.example.data.repository.TvAppRepository(database)
    private val scanner = TvScanner(context)
    val macLinks = com.example.share.MacLinkQueue(AppDatabase.getInstance(context).macLinkDao())
    val tokenStore = TvTokenStore.getInstance(context)
    internal val selectedDevice = MutableStateFlow<TvDeviceEntity?>(null)
    internal val playing = MutableStateFlow(true) // Estimated state, not telemetry from the TV.
    internal val powerStatus = MutableStateFlow<String?>(null)
    private val generation = AtomicLong()
    val targetGeneration: Long get() = generation.get()
    private var wakeJob: Job? = null
    private var addressRecoveryAttempted = false

    val controller = UnifiedTvController(
        context = context,
        tokenStore = tokenStore,
        onTokenReceived = { id, token ->
            scope.launch {
                withContext(Dispatchers.IO) { repository.updateAuthToken(id, token) }
                selectedDevice.value?.takeIf { it.id == id }?.let {
                    selectedDevice.value = it.copy(authToken = token)
                }
            }
        },
        onDeviceMacResolved = { id, mac ->
            scope.launch {
                withContext(Dispatchers.IO) { repository.updateDeviceMac(id, mac) }
                selectedDevice.value?.takeIf { it.id == id }?.let {
                    selectedDevice.value = it.copy(macAddress = mac)
                }
            }
        }
    )

    val macMedia = MacMediaController(scope, controller::runMacMediaScript)

    init {
        scope.launch {
            controller.connectionState.collectLatest { state ->
                if (state is ConnectionState.Error) {
                    selectedDevice.value?.let { recoverTvAddress(it) }
                }
            }
        }
        scope.launch {
            var wasConnected = false
            controller.connectionState.collect { state ->
                if (selectedDevice.value?.deviceType == DeviceType.MACOS) {
                    if (state is ConnectionState.Connected) {
                        if (!wasConnected) macMedia.refreshSelected()
                    } else macMedia.invalidate()
                }
                wasConnected = state is ConnectionState.Connected
            }
        }
    }

    fun selectDevice(device: TvDeviceEntity) {
        addressRecoveryAttempted = false
        applySelection(device)
    }

    private fun applySelection(device: TvDeviceEntity) {
        val old = selectedDevice.value
        if (!device.hasSameControlEndpoint(old)) {
            cancelWake()
            generation.incrementAndGet()
            playing.value = true
            macMedia.reset()
        }
        controller.setActiveDevice(device)
        selectedDevice.value = device
    }

    private suspend fun recoverTvAddress(device: TvDeviceEntity) {
        if (addressRecoveryAttempted || device.deviceType == DeviceType.MACOS) return
        val savedMac = WakeOnLan.formatMacAddress(device.macAddress) ?: return
        addressRecoveryAttempted = true
        val expected = generation.get()
        try {
            val results = withTimeoutOrNull(30_000) { scanner.scanLocalNetwork() } ?: return
            val address = results.asSequence()
                .filter { it.deviceType == device.deviceType && WakeOnLan.formatMacAddress(it.macAddress) == savedMac }
                .map { it.ipAddress }
                .distinct()
                .singleOrNull() ?: return
            if (generation.get() != expected || controller.connectionState.value !is ConnectionState.Error) return
            if (address == device.ipAddress) {
                controller.reconnect()
                return
            }
            val updated = repository.recoverTvAddress(device, address) ?: return
            if (generation.get() == expected &&
                controller.connectionState.value is ConnectionState.Error) {
                // Older Samsung installations may still have a token indexed only by the old IP.
                if (device.deviceType == DeviceType.SAMSUNG_TIZEN &&
                    tokenStore.getSamsungToken(address, device.id, savedMac).isBlank()) {
                    tokenStore.bindSamsungIdentity(device.ipAddress, device.id, savedMac, updated.authToken)
                }
                applySelection(updated)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w("RemoteSession", "Could not recover the saved TV address", error)
        }
    }

    fun clearDevice() {
        cancelWake()
        generation.incrementAndGet()
        macMedia.reset()
        selectedDevice.value = null
        controller.disconnectCurrent()
    }

    fun resumeConnection() {
        addressRecoveryAttempted = false
        selectedDevice.value?.let { controller.resumeDevice(it) }
        if (selectedDevice.value?.deviceType == DeviceType.MACOS) {
            macMedia.invalidate()
            if (controller.connectionState.value is ConnectionState.Connected) macMedia.refreshSelected()
        }
    }

    fun disconnectForBackground() {
        cancelWake()
        generation.incrementAndGet()
        macMedia.invalidate()
        controller.disconnectCurrent()
    }

    fun sendKey(key: RemoteKey) {
        if (key == RemoteKey.POWER) {
            powerToggle()
            return
        }
        // Do not save taps while disconnected and replay them against a later connection.
        if (controller.connectionState.value !is ConnectionState.Connected) return
        if (controller.isCurrentDeviceMac() && macMedia.send(key)) return
        if (key == RemoteKey.PLAY_PAUSE) {
            if (controller.isCurrentDeviceMac()) controller.sendKey(key)
            else {
                val next = !playing.value
                playing.value = next
                controller.sendKey(if (next) RemoteKey.PLAY else RemoteKey.PAUSE)
            }
            return
        }
        when (key) {
            RemoteKey.PLAY -> playing.value = true
            RemoteKey.PAUSE, RemoteKey.STOP -> playing.value = false
            else -> Unit
        }
        controller.sendKey(key)
    }

    fun powerToggle(onMissingMac: ((TvDeviceEntity) -> Unit)? = null) {
        if (wakeJob?.isActive == true) return
        when (controller.connectionState.value) {
            is ConnectionState.Connected -> controller.sendKey(RemoteKey.POWER)
            is ConnectionState.Connecting, is ConnectionState.WaitingAuth -> Unit
            else -> powerOnTv(onMissingMac)
        }
    }

    internal suspend fun wakeTarget(device: TvDeviceEntity) =
        WakeOnLan.powerOnTv(device, TvScanner(context).getSubnetPrefix(), context)

    internal suspend fun wakeForCommand(device: TvDeviceEntity): PowerOnResult {
        if (device.deviceType != DeviceType.SAMSUNG_TIZEN) return wakeTarget(device)
        if (tokenStore.getSamsungToken(device.ipAddress, device.id, device.macAddress, device.authToken).isBlank()) {
            controller.recordWakeRequest(device)
            return wakeTarget(device)
        }
        if (controller.prepareWakeRequest(device)) {
            var sent = false
            try {
                return wakeTarget(device).also { sent = it.success }
            } finally {
                if (!sent) controller.cancelWakeRequest(device)
            }
        }
        if (controller.hasSamsungConnection(device)) return wakeTarget(device)
        return controller.forSavedTarget(device).wakeSamsung { wakeTarget(device) }
    }

    fun powerOnTv(onMissingMac: ((TvDeviceEntity) -> Unit)? = null) {
        if (wakeJob?.isActive == true) return
        val device = selectedDevice.value ?: return
        val expected = generation.get()
        val samsungProbe = controller.prepareWakeRequest(device)
        wakeJob = scope.launch {
            powerStatus.value = "Enviando ráfaga Wake-on-LAN a ${device.name}..."
            val result = wakeTarget(device)
            if (generation.get() != expected) return@launch
            if (result.resolvedMac != null && device.macAddress.isBlank()) {
                withContext(Dispatchers.IO) { repository.updateDeviceMac(device.id, result.resolvedMac) }
                if (generation.get() != expected) return@launch
                selectedDevice.value = selectedDevice.value?.copy(macAddress = result.resolvedMac)
            }
            if (!result.success) {
                controller.cancelWakeRequest(device)
                powerStatus.value = result.message
                if (WakeOnLan.formatMacAddress(device.macAddress) == null) onMissingMac?.invoke(device)
                return@launch
            }
            powerStatus.value = if (samsungProbe)
                "Prueba Samsung: WOL enviado. La conexión se intentará automáticamente a los ${BuildConfig.SAMSUNG_WAKE_RECONNECT_DELAY_MS / 1000} segundos."
            else result.message
            repeat(if (samsungProbe) 30 else 10) {
                delay(1500)
                if (generation.get() != expected) return@launch
                when (controller.connectionState.value) {
                    is ConnectionState.Connected, is ConnectionState.WaitingAuth -> {
                        powerStatus.value = null
                        return@launch
                    }
                    is ConnectionState.Connecting -> Unit
                    else -> {
                        if (samsungProbe) {
                            powerStatus.value = null
                            return@launch
                        }
                        controller.reconnect()
                    }
                }
            }
            delay(1500)
            powerStatus.value = null
        }
    }

    private fun cancelWake() {
        wakeJob?.cancel()
        wakeJob = null
        powerStatus.value = null
    }

    companion object {
        @Volatile private var instance: RemoteSession? = null
        fun getInstance(context: Context): RemoteSession = synchronized(this) {
            val app = context.applicationContext
            instance?.takeIf { it.context === app }
                ?: RemoteSession(app).also { instance = it }
        }
    }
}
