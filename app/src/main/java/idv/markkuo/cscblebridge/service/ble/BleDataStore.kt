package idv.markkuo.cscblebridge.service.ble

import idv.markkuo.cscblebridge.service.ant.AntDevice

/**
 * State shared by the ANT+ callback threads, the GATT binder threads and the BLE
 * notify timer of [BleServer]. Android-free, so it can be unit tested on the JVM.
 *
 * Thread safety: every access goes through [lock]; readers work on copies, so no
 * collection is ever iterated while another thread modifies it. [send] and the
 * error callback run outside the lock.
 */
class BleDataStore<S>(
        private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
        private val staleAfterMs: Long = STALE_AFTER_MS
) {
    companion object {
        /** No ANT+ update for this long, or a lost link, counts as a dropout. */
        const val STALE_AFTER_MS = 3000L
        private val linkDownStates = setOf("Searching", "Signal lost", "Closed")
    }

    private val lock = Any()
    private val lastSeen = HashMap<AntDevice.Key, Long>()
    private val powerTimestamps = HashMap<AntDevice.Key, Long>()
    private val subscribers = LinkedHashMap<S, MutableSet<BleServiceType>>()
    private val antData = HashMap<BleServiceType, ArrayList<AntDevice>>()
    private var selected: Map<BleServiceType, List<AntDevice.Key>> = emptyMap()

    fun addSubscriber(subscriber: S, type: BleServiceType) {
        synchronized(lock) { subscribers.getOrPut(subscriber) { mutableSetOf() }.add(type) }
    }

    fun removeSubscriber(subscriber: S, type: BleServiceType? = null) {
        synchronized(lock) {
            val types = subscribers[subscriber] ?: return
            if (type != null) types.remove(type)
            if (type == null || types.isEmpty()) subscribers.remove(subscriber)
        }
    }

    fun isSubscribed(subscriber: S, type: BleServiceType): Boolean =
            synchronized(lock) { subscribers[subscriber]?.contains(type) == true }

    fun clearSubscribers() { synchronized(lock) { subscribers.clear() } }

    fun updateData(serviceType: BleServiceType, antDevice: AntDevice) {
        synchronized(lock) {
            val devices = antData.getOrPut(serviceType) { ArrayList() }
            devices.removeAll { it.key == antDevice.key }
            devices.add(antDevice)
            val key = antDevice.key
            // Common pages and cadence reuse the mutable device. Only a new power
            // sample may extend the lifetime of the last watt reading.
            val fresh = antDevice !is AntDevice.PwrDevice ||
                    powerTimestamps.put(key, antDevice.pwrTimestamp) != antDevice.pwrTimestamp
            if (antDevice.connectionState in linkDownStates) {
                lastSeen.remove(key)
                return
            }
            if (fresh) lastSeen[key] = clock()
        }
    }

    /** Stores a deep copy: the caller may keep changing its own map. */
    fun setSelected(selectedDevices: Map<BleServiceType, List<AntDevice.Key>>) {
        val copy = selectedDevices.mapValues { it.value.toList() }
        synchronized(lock) { selected = copy }
    }

    /**
     * Calls [send] only for subscribed services with selected data. A service whose
     * payload cannot be built is skipped and reported to [onError], the others are still sent.
     *
     * Dropout (no update for [staleAfterMs] or the ANT+ link is down): Cycling Power is sent
     * with 0 W (crank data unchanged, so cadence falls to 0), so a trainer in PowerMatch mode
     * does not keep following the last wattage; the other services stop notifying.
     */
    fun forEachNotification(onError: (BleServiceType, Exception) -> Unit = { _, _ -> },
                            send: (S, BleServiceType, ByteArray) -> Unit) {
        val subs: Map<S, Set<BleServiceType>>
        val payloads = LinkedHashMap<BleServiceType, ByteArray>()
        val errors = ArrayList<Pair<BleServiceType, Exception>>()
        synchronized(lock) {
            subs = subscribers.mapValues { it.value.toSet() }
            if (subs.isEmpty()) return
            val now = clock()
            for (type in BleServiceType.serviceTypes) {
                val ids = selected[type] ?: continue
                val devices = antData[type]?.filter { ids.contains(it.key) }
                        ?.mapNotNull { device ->
                            when {
                                !isStale(device, now) -> device
                                device is AntDevice.PwrDevice -> device.copy(instantaneousPower = 0)
                                else -> null
                            }
                        }
                if (devices.isNullOrEmpty()) continue
                try {
                    type.getBleData(devices)?.let { payloads[type] = it }
                } catch (e: Exception) {
                    errors.add(type to e)
                }
            }
        }
        errors.forEach { (type, e) -> onError(type, e) }
        subs.forEach { (subscriber, types) ->
            types.forEach { type -> payloads[type]?.let { send(subscriber, type, it) } }
        }
    }

    private fun isStale(device: AntDevice, now: Long): Boolean {
        val seen = lastSeen[device.key] ?: return true
        return now - seen > staleAfterMs || device.connectionState in linkDownStates
    }

    /** "<manufacturer> <deviceId>" of the broadcast device, preferring Cycling Power. */
    fun advertiseName(maxLength: Int): String? = synchronized(lock) {
        val orderedTypes = listOf(
                BleServiceType.CpService, BleServiceType.CscService,
                BleServiceType.HrService, BleServiceType.RscService)
        for (type in orderedTypes) {
            val ids = selected[type] ?: continue
            val device = antData[type]?.firstOrNull { ids.contains(it.key) } ?: continue
            val mfg = device.manufacturerName ?: "ANT+"
            return@synchronized "$mfg ${device.deviceId}".take(maxLength)
        }
        null
    }
}
