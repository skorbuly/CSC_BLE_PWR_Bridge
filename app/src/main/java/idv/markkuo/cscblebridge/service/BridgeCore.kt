package idv.markkuo.cscblebridge.service

import idv.markkuo.cscblebridge.service.ant.AntDevice
import idv.markkuo.cscblebridge.service.ble.BleServiceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** An ANT+ search/connection (implemented by AntDeviceConnector). */
interface AntSearch {
    fun startSearch()
    fun stopSearch()
}

/** Where the bridged data goes (implemented by BleServer). */
interface BridgeOutput {
    fun updateData(serviceType: BleServiceType, antDevice: AntDevice)
    fun setSelected(selectedDevices: Map<BleServiceType, List<Int>>)
    fun stop()
}

/** Remembered broadcast device per sensor type. */
interface PreferredDeviceStore {
    fun get(typeName: String): Int?
    fun set(typeName: String, deviceId: Int)
}

/**
 * Lifecycle and device-selection logic of [AntToBleBridge], Android-free.
 *
 * NOTE: this is the logic extracted from AntToBleBridge as-is
 * (@Synchronized + runBlocking semaphore, stop() nulls the callback).
 */
class BridgeCore(private val prefs: PreferredDeviceStore) {
    private val antConnectors = ArrayList<AntSearch>()
    private var output: BridgeOutput? = null
    private val antDevices = hashMapOf<Int, AntDevice>()
    private val selected = hashMapOf<BleServiceType, ArrayList<Int>>()
    private var serviceCallback: (() -> Unit)? = null
    private var startCallback: (() -> Unit)? = null
    private val lock = Semaphore(1)

    @Volatile
    var isSearching = false
        private set

    @Synchronized
    fun start(output: BridgeOutput, connectors: List<AntSearch>, callback: () -> Unit) {
        serviceCallback = callback
        startCallback = callback
        stop()
        isSearching = true
        antDevices.clear()
        this.output = output
        runBlocking {
            lock.withPermit {
                antConnectors.addAll(connectors)
                antConnectors.forEach { it.startSearch() }
            }
        }
    }

    @Synchronized
    fun onData(data: AntDevice, type: BleServiceType, createConnector: () -> AntSearch) {
        val isNew = !antDevices.containsKey(data.deviceId)
        antDevices[data.deviceId] = data
        output?.updateData(type, data)
        if (isNew) {
            val connector = createConnector()
            runBlocking { lock.withPermit { antConnectors.add(connector) } }
            connector.startSearch()
        }
        val alreadySelected = selected[type]?.any { antDevices[it]?.typeName == data.typeName } ?: false
        if (!alreadySelected) {
            val preferred = prefs.get(data.typeName)
            if (preferred == null || preferred == data.deviceId) {
                selected.getOrPut(type) { arrayListOf() }.add(data.deviceId)
                output?.setSelected(selected)
            }
        }
        startCallback?.invoke()
    }

    fun replaceConnector(isOld: (AntSearch) -> Boolean, create: () -> AntSearch) {
        runBlocking {
            lock.withPermit {
                val old = antConnectors.firstOrNull(isOld) ?: return@withPermit
                old.stopSearch()
                antConnectors.remove(old)
                val replacement = create()
                antConnectors.add(replacement)
                replacement.startSearch()
            }
        }
    }

    @Synchronized
    fun select(data: AntDevice) {
        val list = selected[data.bleType] ?: arrayListOf()
        val existing = list.firstOrNull { antDevices[it]?.typeName == data.typeName }
        if (existing != null) list.remove(existing)
        list.add(data.deviceId)
        selected[data.bleType] = list
        prefs.set(data.typeName, data.deviceId)
        output?.setSelected(selected)
        serviceCallback?.invoke()
    }

    fun devices(): List<AntDevice> = antDevices.values.toList()
    fun selectedDevices(): Map<BleServiceType, List<Int>> = selected

    fun stop() {
        isSearching = false
        runBlocking {
            withContext(Dispatchers.IO) {
                lock.withPermit {
                    antConnectors.forEach { it.stopSearch() }
                    antConnectors.clear()
                    output?.stop()
                    serviceCallback = null
                }
            }
        }
    }
}
