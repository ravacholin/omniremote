package com.example.sleep

import android.content.Context
import com.example.controller.TargetRemoteConnection
import com.example.data.local.TvTokenStore
import com.example.data.model.DeviceType
import com.example.data.model.RemoteKey
import com.example.data.model.TvDeviceEntity
import com.example.network.WakeOnLan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** A private connection to the saved target, independent of the TV currently shown in the UI. */
class TvSleepPowerOff(
    private val context: Context,
    private val powerState: suspend (String) -> Boolean? = { WakeOnLan.samsungPowerState(it) }
) {
    internal enum class Outcome { VERIFIED, SENT, UNCERTAIN, UNREACHABLE, AUTHORIZATION_REQUIRED, IDENTITY_CHANGED, TARGET_CHANGED }

    suspend fun powerOff(device: TvDeviceEntity, canSend: () -> Boolean = { true }): Boolean =
        when (execute(device, canSend)) {
            Outcome.VERIFIED, Outcome.SENT -> true
            else -> false
        }

    internal suspend fun execute(
        device: TvDeviceEntity,
        canSend: () -> Boolean,
        isSavedTarget: suspend () -> Boolean = { true }
    ): Outcome = withContext(Dispatchers.IO) {
        try {
            withTimeoutOrNull(30_000) {
                withPowerOffLock(device.id) {
                    if (!canSend() || device.deviceType == DeviceType.MACOS) return@withPowerOffLock Outcome.UNCERTAIN
                    if (device.deviceType == DeviceType.ANDROID_TV) {
                        val savedMac = WakeOnLan.formatMacAddress(device.macAddress)
                        val observedMac = savedMac?.let { WakeOnLan.fetchMacFromTv(device.ipAddress, device.deviceType) }
                        if (observedMac != null && observedMac != savedMac) return@withPowerOffLock Outcome.IDENTITY_CHANGED
                    }
                    val target = TargetRemoteConnection(context, TvTokenStore.getInstance(context), device)
                    target.use { ready ->
                        when (ready) {
                            TargetRemoteConnection.Readiness.UNREACHABLE -> Outcome.UNREACHABLE
                            TargetRemoteConnection.Readiness.AUTHORIZATION_REQUIRED -> Outcome.AUTHORIZATION_REQUIRED
                            TargetRemoteConnection.Readiness.READY -> when {
                                !isSavedTarget() -> Outcome.TARGET_CHANGED
                                !canSend() -> Outcome.UNCERTAIN
                                device.deviceType == DeviceType.ANDROID_TV ->
                                    if (target.android.powerOff(canSend)) Outcome.VERIFIED else Outcome.UNCERTAIN
                                else -> samsungPowerOff(target, device, canSend)
                            }
                        }
                    }
                }
            } ?: Outcome.UNCERTAIN
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            Outcome.UNCERTAIN
        }
    }

    /**
     * The remote's power button sends KEY_POWER; many Tizen models ignore KEY_POWEROFF.
     * KEY_POWER toggles, so it is never sent to a TV that reports standby. TVs without
     * PowerState (before 2018) close their remote socket in standby, so a ready socket means on.
     */
    private suspend fun samsungPowerOff(target: TargetRemoteConnection, device: TvDeviceEntity, canSend: () -> Boolean): Outcome {
        val before = powerState(device.ipAddress)
        if (before == false) return Outcome.VERIFIED
        if (!canSend() || !target.samsung.sendKey(RemoteKey.POWER)) return Outcome.UNCERTAIN
        if (before == null) return Outcome.SENT
        repeat(STANDBY_CHECKS) {
            delay(STANDBY_INTERVAL_MS)
            if (powerState(device.ipAddress) == false) return Outcome.VERIFIED
        }
        return Outcome.SENT
    }

    private companion object {
        const val STANDBY_CHECKS = 8
        const val STANDBY_INTERVAL_MS = 750L

        class PowerOffLock(val mutex: Mutex = Mutex(), var users: Int = 0)
        val locks = mutableMapOf<Long, PowerOffLock>()

        /** Serializes Sleep expiry and explicit power-off for this target only. */
        suspend fun <T> withPowerOffLock(deviceId: Long, operation: suspend () -> T): T {
            val entry = synchronized(locks) {
                locks.getOrPut(deviceId) { PowerOffLock() }.also { it.users++ }
            }
            try {
                return entry.mutex.withLock { operation() }
            } finally {
                synchronized(locks) {
                    if (--entry.users == 0) locks.remove(deviceId)
                }
            }
        }
    }
}
