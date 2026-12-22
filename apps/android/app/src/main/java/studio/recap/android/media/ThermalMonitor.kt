package studio.recap.android.media

import android.content.Context
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Observes Android PowerManager thermal status changes (API 29+) without leaking Context.
 * Automatically unregisters the listener when the collecting lifecycle/coroutine ends.
 */
class ThermalMonitor(context: Context) {
    private val appContext = context.applicationContext

    fun currentThermalState(): ThermalState {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ThermalState.NOMINAL
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return ThermalState.NOMINAL
        return mapStatus(pm.currentThermalStatus)
    }

    fun observeThermalState(): Flow<ThermalState> = callbackFlow {
        trySend(currentThermalState())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            awaitClose { }
            return@callbackFlow
        }

        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm == null) {
            awaitClose { }
            return@callbackFlow
        }

        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            trySend(mapStatus(status))
        }
        pm.addThermalStatusListener(listener)
        awaitClose {
            pm.removeThermalStatusListener(listener)
        }
    }.distinctUntilChanged()

    companion object {
        fun mapStatus(status: Int): ThermalState = when (status) {
            PowerManager.THERMAL_STATUS_SEVERE,
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalState.THROTTLE_REQUIRED
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalState.MODERATE
            else -> ThermalState.NOMINAL
        }
    }
}
