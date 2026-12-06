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
class BleDataStore<S> {
    private val lock = Any()
    private val subscribers = LinkedHashSet<S>()
    private val antData = HashMap<BleServiceType, ArrayList<AntDevice>>()
    private var selected: Map<BleServiceType, List<Int>> = emptyMap()

    fun addSubscriber(subscriber: S) { synchronized(lock) { subscribers.add(subscriber) } }
    fun removeSubscriber(subscriber: S) { synchronized(lock) { subscribers.remove(subscriber) } }
    fun isSubscribed(subscriber: S): Boolean = synchronized(lock) { subscribers.contains(subscriber) }
    fun clearSubscribers() { synchronized(lock) { subscribers.clear() } }

    fun updateData(serviceType: BleServiceType, antDevice: AntDevice) {
        synchronized(lock) {
            val devices = antData.getOrPut(serviceType) { ArrayList() }
            devices.removeAll { it.deviceId == antDevice.deviceId }
            devices.add(antDevice)
        }
    }

    /** Stores a deep copy: the caller may keep changing its own map. */
    fun setSelected(selectedDevices: Map<BleServiceType, List<Int>>) {
        val copy = selectedDevices.mapValues { it.value.toList() }
        synchronized(lock) { selected = copy }
    }

    /**
     * Calls [send] for every subscriber and every service with selected data. A service whose
     * payload cannot be built is skipped and reported to [onError], the others are still sent.
     */
    fun forEachNotification(onError: (BleServiceType, Exception) -> Unit = { _, _ -> },
                            send: (S, BleServiceType, ByteArray) -> Unit) {
        var subs: List<S> = emptyList()
        val payloads = LinkedHashMap<BleServiceType, ByteArray>()
        val errors = ArrayList<Pair<BleServiceType, Exception>>()
        synchronized(lock) {
            subs = subscribers.toList()
            if (subs.isEmpty()) return
            for (type in BleServiceType.serviceTypes) {
                val ids = selected[type] ?: continue
                val devices = antData[type]?.filter { ids.contains(it.deviceId) }
                if (devices.isNullOrEmpty()) continue
                try {
                    type.getBleData(devices)?.let { payloads[type] = it }
                } catch (e: Exception) {
                    errors.add(type to e)
                }
            }
        }
        errors.forEach { (type, e) -> onError(type, e) }
        subs.forEach { subscriber -> payloads.forEach { (type, data) -> send(subscriber, type, data) } }
    }

    /** "<manufacturer> <deviceId>" of the broadcast device, preferring Cycling Power. */
    fun advertiseName(maxLength: Int): String? = synchronized(lock) {
        val orderedTypes = listOf(
                BleServiceType.CpService, BleServiceType.CscService,
                BleServiceType.HrService, BleServiceType.RscService)
        for (type in orderedTypes) {
            val ids = selected[type] ?: continue
            val device = antData[type]?.firstOrNull { ids.contains(it.deviceId) } ?: continue
            val mfg = device.manufacturerName ?: "ANT+"
            return@synchronized "$mfg ${device.deviceId}".take(maxLength)
        }
        null
    }
}
