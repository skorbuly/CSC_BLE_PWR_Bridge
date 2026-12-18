package idv.markkuo.cscblebridge

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Menu
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import idv.markkuo.cscblebridge.service.MainService
import idv.markkuo.cscblebridge.service.ant.AntDevice
import idv.markkuo.cscblebridge.service.ble.BleServiceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class LaunchActivity: AppCompatActivity(), MainFragment.ServiceStarter, MainService.MainServiceListener {

    private var mService: MainService? = null
    private var serviceIntent: Intent? = null

    // Android 12+ (from upstream v1.4.0): Bluetooth and notification permissions are runtime permissions.
    private val requestPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions.all { it.value }) startService()
    }

    private fun checkPermissionsAndStart() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startService() else requestPermissionLauncher.launch(missing.toTypedArray())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_launch)
    }

    private var toggleActionView: View? = null

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        toggleActionView = menu.findItem(R.id.action_toggle_bridge).actionView
        toggleActionView?.setOnClickListener {
            if (isSearching()) stopService() else checkPermissionsAndStart()
            updateToggleView()
        }
        updateToggleView()
        return true
    }

    /** Updates the action-bar toggle's icon and label to match the current state. */
    private fun updateToggleView() {
        val view = toggleActionView ?: return
        val searching = isSearching()
        view.findViewById<ImageView>(R.id.toggle_icon)
                .setImageResource(if (searching) R.drawable.ic_stop_red else R.drawable.ic_play_green)
        view.findViewById<TextView>(R.id.toggle_label)
                .setText(if (searching) R.string.stop_service else R.string.start_service)
    }

    override fun onResume() {
        super.onResume()
        checkPermissionsAndStart()
    }

    override fun onStop() {
        unbind()
        super.onStop()
    }

    private val connection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            val binder = service as MainService.LocalBinder
            mService = binder.service
            binder.service.addListener(this@LaunchActivity)
            updateToggleView()
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            mService?.removeListener(this@LaunchActivity)
            mService = null
        }
    }

    override fun startService() {
        serviceIntent = Intent(this, MainService::class.java)
        startService(serviceIntent)
        bindService(serviceIntent, connection, 0)
    }

    override fun stopService() {
        runBlocking {
            withContext(Dispatchers.IO) {
                mService?.stopSearching()
                unbind()
                stopService(serviceIntent)
            }
        }
    }

    private fun unbind() {
        try {
            mService?.removeListener(this)
            mService = null
            unbindService(connection)
        } catch (e: IllegalArgumentException) {
            // Expected if not bound
        }
    }

    override fun deviceSelected(antDevice: AntDevice) {
        mService?.deviceSelected(antDevice)
    }

    override fun isSearching(): Boolean = mService?.isSearching ?: false
    override fun searching(isSearching: Boolean) {
        runOnUiThread { updateToggleView() }
    }

    override fun onDevicesUpdated(devices: List<AntDevice>, selectedDevices: Map<BleServiceType, List<AntDevice.Key>>) {
        val mainFragment = mainFragment()
        mainFragment?.setDevices(devices, selectedDevices)
    }

    private fun mainFragment() =
            supportFragmentManager.findFragmentById(R.id.main_fragment) as MainFragment?
}