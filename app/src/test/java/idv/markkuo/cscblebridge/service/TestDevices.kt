package idv.markkuo.cscblebridge.service

import idv.markkuo.cscblebridge.service.ant.AntDevice

object TestDevices {
    fun pwr(id: Int, watts: Int = 200) = AntDevice.PwrDevice(id, "PWR $id", watts, 0, 0L, 0, 0L)
    fun bsd(id: Int) = AntDevice.BsdDevice(id, "BSD $id", 0f, 10L, 100, 0L)
    fun bc(id: Int) = AntDevice.BcDevice(id, "BC $id", 90, 10L, 100L, 0L)
    fun hr(id: Int, bpm: Int = 120) = AntDevice.HRDevice(id, "HR $id", bpm, 0L)

    /** Instantaneous power (sint16 LE) from a Cycling Power Measurement payload. */
    fun watts(payload: ByteArray): Int =
            ((payload[2].toInt() and 0xff) or (payload[3].toInt() shl 8)).toShort().toInt()
}
