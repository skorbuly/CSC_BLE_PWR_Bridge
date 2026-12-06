package idv.markkuo.cscblebridge.service.ble

import idv.markkuo.cscblebridge.service.TestDevices.hr
import idv.markkuo.cscblebridge.service.TestDevices.pwr
import idv.markkuo.cscblebridge.service.TestDevices.watts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 3. point of the review: a dropped-out power meter must not keep broadcasting its last wattage. */
class BleDataStoreDropoutTest {
    private var now = 1_000_000L
    private val store = BleDataStore<String>(clock = { now }, staleAfterMs = 3000).apply {
        addSubscriber("phone")
        setSelected(mapOf(BleServiceType.CpService to listOf(1), BleServiceType.HrService to listOf(7)))
    }

    private fun sent() = ArrayList<Pair<BleServiceType, ByteArray>>().also { out ->
        store.forEachNotification { _, t, d -> out.add(t to d) }
    }

    private fun cpWatts() = sent().filter { it.first == BleServiceType.CpService }.map { watts(it.second) }

    @Test
    fun freshDataIsSentAsIs() {
        store.updateData(BleServiceType.CpService, pwr(1, 250))
        now += 2000
        assertEquals(listOf(250), cpWatts())
    }

    @Test
    fun noUpdateForTooLongSendsZeroWatts() {
        val device = pwr(1, 250)
        store.updateData(BleServiceType.CpService, device)
        now += 3500
        assertEquals(listOf(0), cpWatts())
        // The device itself is not modified (the UI still shows the last reading).
        assertEquals(250, device.instantaneousPower)
    }

    @Test
    fun lostLinkSendsZeroWattsAtOnce() {
        val device = pwr(1, 250)
        store.updateData(BleServiceType.CpService, device)
        device.connectionState = "Signal lost"
        assertEquals(listOf(0), cpWatts())
        device.connectionState = "Searching"
        assertEquals(listOf(0), cpWatts())
    }

    @Test
    fun recoversWhenDataComesBack() {
        val device = pwr(1, 250)
        store.updateData(BleServiceType.CpService, device)
        device.connectionState = "Signal lost"
        now += 10_000
        assertEquals(listOf(0), cpWatts())
        device.connectionState = "Connected"
        device.instantaneousPower = 180
        store.updateData(BleServiceType.CpService, device)
        assertEquals(listOf(180), cpWatts())
    }

    @Test
    fun crankDataIsKeptSoCadenceDecaysNotJumps() {
        val device = pwr(1, 250).apply { cumulativeCrankRevolution = 42L; lastCrankEventTime = 777 }
        store.updateData(BleServiceType.CpService, device)
        val fresh = sent().first { it.first == BleServiceType.CpService }.second
        now += 5000
        val stale = sent().first { it.first == BleServiceType.CpService }.second
        // Only the power field (bytes 2..3) differs.
        assertTrue(fresh.size == stale.size)
        for (i in fresh.indices) if (i != 2 && i != 3) assertEquals("byte $i", fresh[i], stale[i])
    }

    @Test
    fun staleHeartRateIsNotSentAtAll() {
        store.updateData(BleServiceType.HrService, hr(7, 140))
        assertTrue(sent().any { it.first == BleServiceType.HrService })
        now += 5000
        assertTrue(sent().none { it.first == BleServiceType.HrService })
    }
}
