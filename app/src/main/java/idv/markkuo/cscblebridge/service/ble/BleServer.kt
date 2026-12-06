package idv.markkuo.cscblebridge.service.ble

import android.bluetooth.*
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.util.Log
import idv.markkuo.cscblebridge.service.BridgeOutput
import idv.markkuo.cscblebridge.service.ant.AntDevice
import java.util.*
import java.util.concurrent.Semaphore

class BleServer : BridgeOutput {
    companion object {
        private const val TAG = "BleServer"
        private const val UPDATE_INTERVAL_MS = 1000L
        private const val PREFS = "ble_bridge_prefs"
        private const val KEY_ORIGINAL_NAME = "original_bt_name"
        // BLE local name length is limited; keep the advertised name reasonably short.
        private const val MAX_NAME_LENGTH = 26
    }

    // The advertised BLE name is the device's global Bluetooth name. We override it
    // with the broadcast ANT+ device (manufacturer + id) so receivers can tell two
    // bridges apart, and restore the original name when the server stops.
    private var pendingReAdvertise = false
    private var bluetoothManager: BluetoothManager? = null
    private var context: Context? = null
    @Volatile
    private var server: BluetoothGattServer? = null
    private var timer: Timer? = null
    private var bluetoothLeAdvertiser: BluetoothLeAdvertiser? = null
    // Refilled on every (re)start: after Bluetooth off/on the GATT services must be created again.
    private val servicesToCreate = ArrayList<BleServiceType>()
    private val mutex = Semaphore(1)
    // Subscribers, ANT+ data and selection: touched by the ANT+, GATT binder and Timer threads.
    private val store = BleDataStore<BluetoothDevice>()

    fun startServer(context: Context) {
        this.context = context
        bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?
        val bluetoothAdapter: BluetoothAdapter = bluetoothManager?.adapter
                ?: throw UnsupportedOperationException("Bluetooth adapter is not supported")
        if (!checkBluetoothSupport(bluetoothAdapter, context.packageManager)) {
            throw UnsupportedOperationException("Bluetooth LE isn't supported")
        }

        // Remember the original Bluetooth name once, so we can restore it later.
        saveOriginalNameIfNeeded(context, bluetoothAdapter)

        // Register for system Bluetooth events
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        context.registerReceiver(bluetoothReceiver, filter)

        if (!bluetoothAdapter.isEnabled) {
            Log.d(TAG, "Bluetooth is currently disabled...enabling")
            bluetoothAdapter.enable()
        } else {
            Log.d(TAG, "Bluetooth enabled...starting services")
            startAdvertising()
            startupInternal(context)
        }
    }

    override fun updateData(serviceType: BleServiceType, antDevice: AntDevice) {
        store.updateData(serviceType, antDevice)
    }

    override fun setSelected(selectedDevices: Map<BleServiceType, List<Int>>) {
        store.setSelected(selectedDevices)
    }

    override fun stop() {
        stopServer()
    }

    private fun startupInternal(context: Context) {
        bluetoothManager = bluetoothManager ?: context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager?
        server?.close()
        server = bluetoothManager?.openGattServer(context, gattServerCallback)
                ?: throw UnsupportedOperationException("Bluetooth manager could not be created")

        mutex.acquire()
        servicesToCreate.clear()
        servicesToCreate.addAll(BleServiceType.serviceTypes)
        mutex.release()

        createNextService()

        timer?.cancel()
        timer = Timer().apply {
            schedule(object : TimerTask() {
                override fun run() {
                    // An exception escaping a TimerTask kills the Timer for good: BLE output stops.
                    try {
                        notifyRegisteredDevices()
                    } catch (t: Throwable) {
                        Log.e(TAG, "BLE notify failed", t)
                    }
                }
            }, UPDATE_INTERVAL_MS, UPDATE_INTERVAL_MS)
        }
    }

    private fun createNextService() {
        mutex.acquire()
        if (servicesToCreate.isNotEmpty()) {
            createService(servicesToCreate[0])
            servicesToCreate.removeFirst()
        }
        mutex.release()
    }

    fun notifyRegisteredDevices() {
        // Keep the advertised BLE name in sync with whatever is being broadcast.
        updateAdvertisedName()
        val gattServer = server ?: return
        store.forEachNotification({ type, e ->
            Log.w(TAG, "Cannot build ${type.measurement} data", e)
        }) { device, bleService, data ->
            val service = gattServer.getService(bleService.serviceId)
            if (service == null) {
                Log.v(TAG, "Service ${bleService.serviceId} was not found as an installed service")
                return@forEachNotification
            }
            val measurementCharacteristic: BluetoothGattCharacteristic = service
                    .getCharacteristic(bleService.measurement)
            if (!measurementCharacteristic.setValue(data)) {
                Log.w(TAG, "${bleService.measurement} Measurement data isn't set properly!")
            }
            // false is used to send a notification
            gattServer.notifyCharacteristicChanged(device, measurementCharacteristic, false)
        }
    }

    fun stopServer() {
        // Restore the original Bluetooth name before we lose the context.
        restoreOriginalName()
        try {
            this.context?.unregisterReceiver(bluetoothReceiver)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Bluetooth receiver was not registered")
        }
        stopAdvertising()
        shutdownGatt()
        context = null
    }

    /** Bluetooth went off: drop the GATT server and the notify timer, but keep listening for STATE_ON. */
    private fun shutdownGatt() {
        timer?.cancel()
        timer = null
        server?.close()
        server = null
        store.clearSubscribers()
    }

    /**
     * Begin advertising over Bluetooth that this device is connectable
     */
    private fun startAdvertising() {
        val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
        if (bluetoothAdapter == null) {
            Log.e(TAG, "Failed to create bluetooth adapter")
            return
        }
        bluetoothLeAdvertiser = bluetoothAdapter.bluetoothLeAdvertiser
        bluetoothLeAdvertiser?.let { it ->
            val settings = AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setConnectable(true)
                    .setTimeout(0)
                    .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                    .build()
            // Service UUIDs go in the advertisement; the device name goes in the scan
            // response so a longer "Manufacturer 12345" name still fits within the limits.
            val dataBuilder = AdvertiseData.Builder().setIncludeTxPowerLevel(true)
            BleServiceType.serviceTypes.forEach { objectInstance ->
                dataBuilder.addServiceUuid(ParcelUuid(objectInstance.serviceId))
            }
            val scanResponse = AdvertiseData.Builder().setIncludeDeviceName(true).build()
            it.startAdvertising(settings, dataBuilder.build(), scanResponse, mAdvertiseCallback)
        } ?: Log.w(TAG, "Failed to create advertiser")
    }

    /**
     * Callback to receive information about the advertisement process
     */
    private val mAdvertiseCallback: AdvertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            Log.i(TAG, "LE Advertise Started: $settingsInEffect")
        }

        override fun onStartFailure(errorCode: Int) {
            Log.w(TAG, "LE Advertise Failed: $errorCode")
        }
    }

    /**
     * Stop Bluetooth advertisements
     */
    private fun stopAdvertising() {
        if (bluetoothLeAdvertiser == null) return
        try {
            bluetoothLeAdvertiser?.stopAdvertising(mAdvertiseCallback)
        } catch (e: Exception) {
            // Throws when the adapter is already off.
            Log.w(TAG, "stopAdvertising failed", e)
        }
    }

    private fun restartAdvertising() {
        stopAdvertising()
        startAdvertising()
    }

    /**
     * Computes the BLE name to advertise from the currently broadcast ANT+ device,
     * as "<manufacturer> <deviceId>" (e.g. "Wahoo Fitness 39306"). Prefers the
     * Cycling Power selection, then falls back to any other selected device.
     * Returns null when nothing is selected yet.
     */
    private fun computeAdvertiseName(): String? = store.advertiseName(MAX_NAME_LENGTH)

    /**
     * Sets the Bluetooth adapter name to match the broadcast device. The name change
     * is asynchronous, so the advertisement is refreshed on the following tick once
     * the new name has propagated.
     */
    private fun updateAdvertisedName() {
        val adapter = bluetoothManager?.adapter ?: return
        val desired = computeAdvertiseName() ?: return
        try {
            if (adapter.name != desired) {
                adapter.name = desired
                pendingReAdvertise = true
            } else if (pendingReAdvertise) {
                pendingReAdvertise = false
                restartAdvertising()
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Missing BLUETOOTH_CONNECT permission to set device name", e)
        }
    }

    private fun saveOriginalNameIfNeeded(context: Context, adapter: BluetoothAdapter) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // Store the original name only on the first clean start; if a previous run
        // crashed without restoring, the stored value is still the real original.
        if (!prefs.contains(KEY_ORIGINAL_NAME)) {
            try {
                adapter.name?.let { prefs.edit().putString(KEY_ORIGINAL_NAME, it).apply() }
            } catch (e: SecurityException) {
                Log.w(TAG, "Cannot read Bluetooth name", e)
            }
        }
    }

    private fun restoreOriginalName() {
        val adapter = bluetoothManager?.adapter ?: return
        val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE) ?: return
        val original = prefs.getString(KEY_ORIGINAL_NAME, null) ?: return
        try {
            adapter.name = original
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot restore Bluetooth name", e)
        }
        // Intentionally keep the stored original name: setName() is async, so a quick
        // stop/start would otherwise re-capture the still-overridden name as "original".
    }

    private fun checkBluetoothSupport(bluetoothAdapter: BluetoothAdapter?, packageManager: PackageManager): Boolean {
        return !(bluetoothAdapter == null || !packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
    }

    private fun createService(type: BleServiceType) {
        BluetoothGattService(type.serviceId, BluetoothGattService.SERVICE_TYPE_PRIMARY).also {
            val measurement = BluetoothGattCharacteristic(type.measurement,
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                    BluetoothGattCharacteristic.PERMISSION_READ)
            val configDescriptor = BluetoothGattDescriptor(BleServiceType.CLIENT_CONFIG,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE)
            measurement.addDescriptor(configDescriptor)
            it.addCharacteristic(measurement)

            if (type.feature != null) {
                val feature = BluetoothGattCharacteristic(type.feature,
                        BluetoothGattCharacteristic.PROPERTY_READ,
                        BluetoothGattCharacteristic.PERMISSION_READ)
                it.addCharacteristic(feature)
            }
            server?.addService(it) ?: throw IllegalStateException("Server must be started before adding a service")
        }
    }

    private val bluetoothReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF)) {
                BluetoothAdapter.STATE_ON -> {
                    startAdvertising()
                    startupInternal(context)
                }
                BluetoothAdapter.STATE_OFF -> {
                    stopAdvertising()
                    shutdownGatt()
                }
            }
        }
    }

    private val gattServerCallback: BluetoothGattServerCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            Log.i(TAG, "onServiceAdded(): status:$status, service:$service")
            createNextService()
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (store.isSubscribed(device)) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    Log.i(TAG, "BluetoothDevice DISCONNECTED: " + device.name + " [" + device.address + "]")
                    //Remove device from any active subscriptions
                    store.removeSubscriber(device)
                } else {
                    Log.i(TAG, "onConnectionStateChange() status:$status->$newState, device$device")
                }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            Log.v(TAG, "onNotificationSent() device: ${device.name} result:$status")
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            Log.d(TAG, "onMtuChanged:$device =>$mtu")
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int,
                                                 characteristic: BluetoothGattCharacteristic) {

            val uuid = characteristic.uuid
            val feature = BleServiceType.serviceTypes.firstOrNull {
                it.feature == uuid
            }
            val measurement = BleServiceType.serviceTypes.firstOrNull {
                it.measurement == uuid
            }

            if (feature != null || measurement != null) {
                server!!.sendResponse(device,
                        requestId,
                        BluetoothGatt.GATT_SUCCESS,
                        0,
                        feature?.getSupportedFeatures())
            } else {
                server!!.sendResponse(device,
                        requestId,
                        BluetoothGatt.GATT_FAILURE,
                        0,
                        null)
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int,
                                             descriptor: BluetoothGattDescriptor) {
            if (BleServiceType.CLIENT_CONFIG == descriptor.uuid) {
                Log.d(TAG, "Config descriptor read")
                val returnValue: ByteArray = if (store.isSubscribed(device)) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
                server!!.sendResponse(device,
                        requestId,
                        BluetoothGatt.GATT_SUCCESS,
                        offset,
                        returnValue)
            } else {
                Log.w(TAG, "Unknown descriptor read request")
                server!!.sendResponse(device,
                        requestId,
                        BluetoothGatt.GATT_FAILURE,
                        offset,
                        null)
            }
        }

        override fun onDescriptorWriteRequest(device: BluetoothDevice, requestId: Int,
                                              descriptor: BluetoothGattDescriptor,
                                              preparedWrite: Boolean, responseNeeded: Boolean,
                                              offset: Int, value: ByteArray) {
            if (BleServiceType.CLIENT_CONFIG == descriptor.uuid) {
                if (Arrays.equals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE, value)) {
                    Log.d(TAG, "Subscribe device to notifications: $device")
                    store.addSubscriber(device)
                } else if (Arrays.equals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE, value)) {
                    Log.d(TAG, "Unsubscribe device from notifications: $device")
                    store.removeSubscriber(device)
                }
                if (responseNeeded) {
                    server!!.sendResponse(device,
                            requestId,
                            BluetoothGatt.GATT_SUCCESS,
                            0,
                            null)
                }
            } else {
                Log.w(TAG, "Unknown descriptor write request")
                if (responseNeeded) {
                    server!!.sendResponse(device,
                            requestId,
                            BluetoothGatt.GATT_FAILURE,
                            0,
                            null)
                }
            }
        }
    }
}