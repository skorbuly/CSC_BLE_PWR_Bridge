package idv.markkuo.cscblebridge.service

import android.content.Context
import com.dsi.ant.plugins.antplus.pcc.defines.DeviceState
import com.dsi.ant.plugins.antplus.pcc.defines.RequestAccessResult
import idv.markkuo.cscblebridge.service.ant.*
import idv.markkuo.cscblebridge.service.ble.BleServer
import idv.markkuo.cscblebridge.service.ble.BleServiceType

/**
 * Wires the ANT+ connectors and the BLE server to [BridgeCore], which holds the
 * state and the locking rules. Nothing here blocks or holds a lock while calling
 * into the ANT+ plugin.
 */
class AntToBleBridge {

    companion object {
        private const val PREFS = "antcast_prefs"
    }

    @Volatile
    private var appContext: Context? = null

    private val core = BridgeCore(object : PreferredDeviceStore {
        // Persisted per-sensor-type broadcast preference (keyed by typeName so speed and
        // cadence are tracked separately). Survives service/process restarts.
        override fun get(typeName: String): Int? {
            val id = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    ?.getInt(prefKey(typeName), -1) ?: -1
            return if (id >= 0) id else null
        }

        override fun set(typeName: String, deviceId: Int) {
            appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    ?.edit()?.putInt(prefKey(typeName), deviceId)?.apply()
        }

        private fun prefKey(typeName: String) = "preferred_" + typeName.replace(' ', '_')
    })

    val isSearching: Boolean
        get() = core.isSearching

    /** Snapshot of the known ANT+ devices. */
    fun devices(): List<AntDevice> = core.devices()

    /** Snapshot of the broadcast selection. */
    fun selectedDevices(): Map<BleServiceType, List<AntDevice.Key>> = core.selectedDevices()

    @Synchronized
    fun startup(service: Context, callback: () -> Unit) {
        appContext = service.applicationContext
        core.stop()
        val bleServer = BleServer().apply { startServer(service) }
        core.start(bleServer, listOf(
                createBsdConnector(service),
                createBcConnector(service),
                createHrConnector(service),
                createSsConnector(service),
                createPwrConnector(service)
        ), callback)
    }

    fun deviceSelected(data: AntDevice) = core.select(data)

    fun stop() = core.stop()

    private abstract inner class Listener<D : AntDevice> : AntDeviceConnector.DeviceManagerListener<D> {
        override fun onDeviceStateChanged(result: RequestAccessResult, deviceState: DeviceState) {}
        override fun onCombinedSensor(antDeviceConnector: AntDeviceConnector<*, *>, deviceId: Int) {
            // Not supported
        }
    }

    private fun createHrConnector(service: Context): HRConnector =
            HRConnector(service, object : Listener<AntDevice.HRDevice>() {
                override fun onDataUpdated(data: AntDevice.HRDevice) =
                        core.onData(data, BleServiceType.HrService) { createHrConnector(service) }
            })

    private fun createSsConnector(service: Context): SSConnector =
            SSConnector(service, object : Listener<AntDevice.SSDevice>() {
                override fun onDataUpdated(data: AntDevice.SSDevice) =
                        core.onData(data, BleServiceType.RscService) { createSsConnector(service) }
            })

    private fun createPwrConnector(service: Context): PwrConnector =
            PwrConnector(service, object : Listener<AntDevice.PwrDevice>() {
                override fun onDataUpdated(data: AntDevice.PwrDevice) =
                        core.onData(data, BleServiceType.CpService) { createPwrConnector(service) }
            })

    private fun createBsdConnector(service: Context, isCombinedSensor: Boolean = false): BsdConnector {
        return BsdConnector(service, object : Listener<AntDevice.BsdDevice>() {
            override fun onDataUpdated(data: AntDevice.BsdDevice) =
                    core.onData(data, BleServiceType.CscService) { createBsdConnector(service) }

            override fun onCombinedSensor(antDeviceConnector: AntDeviceConnector<*, *>, deviceId: Int) {
                core.replaceConnector({ it is BcConnector && !it.isCombinedSensor }) {
                    createBcConnector(service, true)
                }
            }
        }, isCombinedSensor)
    }

    private fun createBcConnector(service: Context, isCombinedSensor: Boolean = false): BcConnector {
        return BcConnector(service, object : Listener<AntDevice.BcDevice>() {
            override fun onDataUpdated(data: AntDevice.BcDevice) =
                    core.onData(data, BleServiceType.CscService) { createBcConnector(service) }

            override fun onCombinedSensor(antDeviceConnector: AntDeviceConnector<*, *>, deviceId: Int) {
                core.replaceConnector({ it is BsdConnector && !it.isCombinedSensor }) {
                    createBsdConnector(service, true)
                }
            }
        }, isCombinedSensor)
    }
}
