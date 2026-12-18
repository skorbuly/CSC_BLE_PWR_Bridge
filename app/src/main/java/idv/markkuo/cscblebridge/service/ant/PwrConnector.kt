package idv.markkuo.cscblebridge.service.ant

import android.content.Context
import com.dsi.ant.plugins.antplus.pcc.AntPlusBikePowerPcc
import com.dsi.ant.plugins.antplus.pccbase.AntPluginPcc
import com.dsi.ant.plugins.antplus.pccbase.PccReleaseHandle

class PwrConnector(context: Context, listener: DeviceManagerListener<AntDevice.PwrDevice>): AntDeviceConnector<AntPlusBikePowerPcc, AntDevice.PwrDevice>(context, listener) {

    override fun requestAccess(context: Context, resultReceiver: AntPluginPcc.IPluginAccessResultReceiver<AntPlusBikePowerPcc>, stateChangedReceiver: AntPluginPcc.IDeviceStateChangeReceiver, deviceNumber: Int): PccReleaseHandle<AntPlusBikePowerPcc> {
        return AntPlusBikePowerPcc.requestAccess(context, deviceNumber, 0, resultReceiver, stateChangedReceiver)
    }

    override fun subscribeToEvents(pcc: AntPlusBikePowerPcc) {
        getDevice(pcc).resetCadence()
        // Calculated (instantaneous) power in watts. Works across all power meter data sources.
        pcc.subscribeCalculatedPowerEvent { estTimestamp, _, _, calculatedPower ->
            val device = getDevice(pcc)
            device.instantaneousPower = calculatedPower.toInt()
            device.pwrTimestamp = estTimestamp
            listener.onDataUpdated(device)
        }

        // Instantaneous cadence (RPM). Used for display and to synthesize the BLE crank
        // revolution count + last crank event time.
        pcc.subscribeInstantaneousCadenceEvent { estTimestamp, _, _, instantaneousCadence ->
            val device = getDevice(pcc)
            device.recordCadence(estTimestamp, instantaneousCadence)
            listener.onDataUpdated(device)
        }

        // Optional left/right pedal power balance, reported by dual-sided meters.
        // Single-sided meters / trainers send an out-of-range sentinel (e.g. 0xFF)
        // instead of a real percentage; only accept a valid 0..100 value.
        pcc.subscribePedalPowerBalanceEvent { _, _, rightPedalIndicator, pedalPowerPercentage ->
            if (pedalPowerPercentage in 0..100) {
                val device = getDevice(pcc)
                if (rightPedalIndicator) {
                    device.pedalBalanceRight = pedalPowerPercentage
                    device.pedalBalanceLeft = 100 - pedalPowerPercentage
                } else {
                    device.pedalBalanceLeft = pedalPowerPercentage
                    device.pedalBalanceRight = 100 - pedalPowerPercentage
                }
                listener.onDataUpdated(device)
            }
        }

        // Common pages: manufacturer/model/firmware, serial, battery, RSSI.
        subscribeCommonPages(pcc, getDevice(pcc))
    }

    override fun init(deviceNumber: Int, deviceName: String): AntDevice.PwrDevice {
        return AntDevice.PwrDevice(deviceNumber, deviceName, 0, 0, 0L, 0, 0L)
    }
}
