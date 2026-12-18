package idv.markkuo.cscblebridge.service

import idv.markkuo.cscblebridge.service.ant.AntDevice
import idv.markkuo.cscblebridge.service.ble.BleServiceType

/** An ANT+ search/connection (implemented by AntDeviceConnector). */
interface AntSearch {
    fun startSearch()
    fun stopSearch()
}

/** Where the bridged data goes (implemented by BleServer). Must not call back into [BridgeCore]. */
interface BridgeOutput {
    fun updateData(serviceType: BleServiceType, antDevice: AntDevice)
    fun setSelected(selectedDevices: Map<BleServiceType, List<AntDevice.Key>>)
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
 * Locking rules (they are what prevents the deadlocks of the old bridge):
 * - one plain lock guards all state; it is only held for short, non-blocking work;
 * - ANT+ calls (startSearch/stopSearch, which may deliver callbacks and wait for them),
 *   [BridgeOutput.stop] and the UI callback are always made outside the lock;
 * - after stop() every ANT+ callback is ignored, so no orphaned search can be started;
 *   a search started concurrently with stop() is stopped again ([startTracked]).
 */
class BridgeCore(private val prefs: PreferredDeviceStore) {
    private val lock = Any()
    private val connectors = ArrayList<AntSearch>()
    private val antDevices = LinkedHashMap<AntDevice.Key, AntDevice>()
    private val selected = HashMap<BleServiceType, ArrayList<AntDevice.Key>>()
    private var output: BridgeOutput? = null
    private var callback: (() -> Unit)? = null

    @Volatile
    var isSearching = false
        private set

    fun start(output: BridgeOutput, initialConnectors: List<AntSearch>, callback: () -> Unit) {
        stop()
        synchronized(lock) {
            antDevices.clear()
            this.output = output
            this.callback = callback
            connectors.addAll(initialConnectors)
            isSearching = true
            output.setSelected(selectedCopy())
        }
        initialConnectors.forEach { startTracked(it) }
    }

    fun stop() {
        var toStop: List<AntSearch> = emptyList()
        var oldOutput: BridgeOutput? = null
        synchronized(lock) {
            isSearching = false
            toStop = connectors.toList()
            connectors.clear()
            oldOutput = output
            output = null
            callback = null
        }
        toStop.forEach { it.stopSearch() }
        oldOutput?.stop()
    }

    /** ANT+ data or state update. A device seen for the first time starts one more search. */
    fun onData(data: AntDevice, type: BleServiceType, createConnector: () -> AntSearch) {
        var newConnector: AntSearch? = null
        var cb: (() -> Unit)? = null
        synchronized(lock) {
            if (!isSearching) return
            val isNew = !antDevices.containsKey(data.key)
            antDevices[data.key] = data
            output?.updateData(type, data)
            if (isNew) {
                newConnector = createConnector().also { connectors.add(it) }
            }
            // Auto-select for broadcast. If a device of this exact sensor type is not yet
            // selected, pick the remembered ("preferred") device when it shows up; if there
            // is no saved preference, pick the first one seen. When a preference exists for a
            // different device, wait for it instead of auto-switching to whatever is available.
            val alreadySelected = selected[type]?.any { it.typeName == data.typeName } ?: false
            if (!alreadySelected) {
                val preferred = prefs.get(data.typeName)
                if (preferred == null || preferred == data.deviceId) {
                    selected.getOrPut(type) { ArrayList() }.add(data.key)
                    output?.setSelected(selectedCopy())
                }
            }
            cb = callback
        }
        newConnector?.let { startTracked(it) }
        cb?.invoke()
    }

    /** Replaces the first connector matching [isOld] (combined speed/cadence sensor). */
    fun replaceConnector(isOld: (AntSearch) -> Boolean, create: () -> AntSearch) {
        val (old, replacement) = synchronized(lock) {
            if (!isSearching) return
            val found = connectors.firstOrNull(isOld) ?: return
            connectors.remove(found)
            val created = create()
            connectors.add(created)
            found to created
        }
        old.stopSearch()
        startTracked(replacement)
    }

    /** Manual choice from the UI: replaces the selected device of the same sensor type and is remembered. */
    fun select(data: AntDevice) {
        var cb: (() -> Unit)? = null
        synchronized(lock) {
            val list = selected.getOrPut(data.bleType) { ArrayList() }
            val existing = list.firstOrNull { it.typeName == data.typeName }
            if (existing != null) list.remove(existing)
            list.add(data.key)
            prefs.set(data.typeName, data.deviceId)
            output?.setSelected(selectedCopy())
            cb = callback
        }
        cb?.invoke()
    }

    fun devices(): List<AntDevice> = synchronized(lock) { antDevices.values.toList() }

    fun selectedDevices(): Map<BleServiceType, List<AntDevice.Key>> = synchronized(lock) { selectedCopy() }

    private fun selectedCopy(): Map<BleServiceType, List<AntDevice.Key>> = selected.mapValues { it.value.toList() }

    private fun startTracked(connector: AntSearch) {
        connector.startSearch()
        val stillWanted = synchronized(lock) { isSearching && connectors.contains(connector) }
        if (!stillWanted) connector.stopSearch()
    }
}
