package idv.markkuo.cscblebridge.service.ble

import idv.markkuo.cscblebridge.service.ant.AntDevice

/**
 * State shared by the ANT+ callback threads, the GATT binder threads and the BLE
 * notify timer of [BleServer]. Android-free, so it can be unit tested on the JVM.
 *
 * NOTE: this is the logic extracted from BleServer as-is (plain collections, no locking).
 */
class BleDataStore<S> {
    private val subscribers = HashSet<S>()
    private val antData = hashMapOf<BleServiceType, ArrayList<AntDevice>>()
    private var selected: Map<BleServiceType, List<Int>> = HashMap()

    fun addSubscriber(subscriber: S) { subscribers.add(subscriber) }
    fun removeSubscriber(subscriber: S) { subscribers.remove(subscriber) }
    fun isSubscribed(subscriber: S): Boolean = subscribers.contains(subscriber)
    fun clearSubscribers() { subscribers.clear() }

    fun updateData(serviceType: BleServiceType, antDevice: AntDevice) {
        antData[serviceType]?.let { devices ->
            val alreadyExists: AntDevice? = devices.firstOrNull { it.deviceId == antDevice.deviceId }
            if (alreadyExists != null) {
                devices.remove(alreadyExists)
            }
            devices.add(antDevice)
            return
        }
        antData[serviceType] = arrayListOf(antDevice)
    }

    fun setSelected(selectedDevices: Map<BleServiceType, List<Int>>) {
        selected = selectedDevices
    }

    /** Calls [send] for every subscriber and every service with selected data. */
    fun forEachNotification(onError: (BleServiceType, Exception) -> Unit = { _, _ -> },
                            send: (S, BleServiceType, ByteArray) -> Unit) {
        subscribers.forEach { subscriber ->
            BleServiceType.serviceTypes.forEach { type ->
                val selectedAntDevices = antData[type]?.filter { selected[type]?.contains(it.deviceId) ?: false }
                if (selectedAntDevices != null && selectedAntDevices.isNotEmpty()) {
                    type.getBleData(selectedAntDevices)?.let { send(subscriber, type, it) }
                }
            }
        }
    }

    /** "<manufacturer> <deviceId>" of the broadcast device, preferring Cycling Power. */
    fun advertiseName(maxLength: Int): String? {
        val orderedTypes = listOf(
                BleServiceType.CpService, BleServiceType.CscService,
                BleServiceType.HrService, BleServiceType.RscService)
        for (type in orderedTypes) {
            val ids = selected[type] ?: continue
            val device = antData[type]?.firstOrNull { ids.contains(it.deviceId) } ?: continue
            val mfg = device.manufacturerName ?: "ANT+"
            return "$mfg ${device.deviceId}".take(maxLength)
        }
        return null
    }
}
