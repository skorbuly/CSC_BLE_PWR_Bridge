package idv.markkuo.cscblebridge.service.ble

import idv.markkuo.cscblebridge.service.TestDevices.bc
import idv.markkuo.cscblebridge.service.TestDevices.bsd
import idv.markkuo.cscblebridge.service.TestDevices.hr
import idv.markkuo.cscblebridge.service.TestDevices.pwr
import idv.markkuo.cscblebridge.service.TestDevices.watts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import idv.markkuo.cscblebridge.service.ant.AntDevice
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class BleDataStoreTest {

    private fun sent(store: BleDataStore<String>,
                     onError: (BleServiceType, Exception) -> Unit = { _, _ -> }): List<Triple<String, BleServiceType, ByteArray>> {
        val out = ArrayList<Triple<String, BleServiceType, ByteArray>>()
        store.forEachNotification(onError) { s, t, d -> out.add(Triple(s, t, d)) }
        return out
    }

    @Test
    fun subscriptionsAreIndependentPerPhoneAndMeasurement() {
        val store = BleDataStore<String>()
        val power = BleServiceType.CpService
        val pulse = BleServiceType.HrService
        store.updateData(power, pwr(1))
        store.updateData(pulse, hr(1))
        store.setSelected(mapOf(power to listOf(pwr(1).key), pulse to listOf(hr(1).key)))
        store.addSubscriber("phone", power)
        store.addSubscriber("phone", pulse)
        store.addSubscriber("watch", pulse)
        assertEquals(3, sent(store).size)
        store.removeSubscriber("phone", pulse)
        assertTrue(!store.isSubscribed("phone", pulse))
        assertEquals(setOf("phone" to power, "watch" to pulse), sent(store).map { it.first to it.second }.toSet())
        store.removeSubscriber("phone")
        assertEquals("watch", sent(store).single().first)
    }

    @Test
    fun combinedSensorKeepsBothMeasurementsAndIndependentSelection() {
        val store = BleDataStore<String>()
        val type = BleServiceType.CscService
        store.addSubscriber("phone", type)
        store.updateData(type, bsd(7))
        store.updateData(type, bc(7))
        store.setSelected(mapOf(type to listOf(bsd(7).key, bc(7).key)))
        assertEquals(3, sent(store).single().third.first().toInt())
        store.setSelected(mapOf(type to listOf(bc(7).key)))
        assertEquals(2, sent(store).single().third.first().toInt())
    }

    @Test
    fun sendsSelectedPowerToEverySubscriber() {
        val store = BleDataStore<String>()
        store.addSubscriber("phone", BleServiceType.CpService)
        store.addSubscriber("watch", BleServiceType.CpService)
        store.updateData(BleServiceType.CpService, pwr(1, 250))
        store.updateData(BleServiceType.CpService, pwr(2, 999))
        store.setSelected(mapOf(BleServiceType.CpService to listOf(pwr(1).key)))

        val out = sent(store)
        assertEquals(setOf("phone", "watch"), out.map { it.first }.toSet())
        assertTrue(out.all { it.second == BleServiceType.CpService && watts(it.third) == 250 })
    }

    /** The bridge kept mutating the very map it handed over; the store must keep its own copy. */
    @Test
    fun selectionIsCopiedNotShared() {
        val store = BleDataStore<String>()
        store.addSubscriber("phone", BleServiceType.CpService)
        store.updateData(BleServiceType.CpService, pwr(1, 200))
        store.updateData(BleServiceType.CpService, pwr(2, 300))
        val callerMap = hashMapOf<BleServiceType, ArrayList<AntDevice.Key>>(BleServiceType.CpService to arrayListOf(pwr(1).key))
        store.setSelected(callerMap)

        callerMap[BleServiceType.CpService]!!.add(pwr(2).key)

        assertEquals(listOf(200), sent(store).map { watts(it.third) })
    }

    /** One service with unusable data (here 3 CSC devices) must not stop the others (Timer thread died before). */
    @Test
    fun badServiceDataDoesNotStopOtherServices() {
        val store = BleDataStore<String>()
        store.addSubscriber("phone", BleServiceType.CpService)
        store.addSubscriber("phone", BleServiceType.CscService)
        store.updateData(BleServiceType.CscService, bsd(1))
        store.updateData(BleServiceType.CscService, bsd(2))
        store.updateData(BleServiceType.CscService, bc(3))
        store.updateData(BleServiceType.CpService, pwr(4, 180))
        store.setSelected(mapOf(
                BleServiceType.CscService to listOf(bsd(1).key, bsd(2).key, bc(3).key),
                BleServiceType.CpService to listOf(pwr(4).key)))

        val errors = ArrayList<BleServiceType>()
        val out = sent(store) { t, _ -> errors.add(t) }

        assertEquals(listOf(BleServiceType.CpService), out.map { it.second })
        assertEquals(listOf<BleServiceType>(BleServiceType.CscService), errors)
    }

    @Test
    fun advertiseNamePrefersPower() {
        val store = BleDataStore<String>()
        store.updateData(BleServiceType.HrService, hr(7))
        store.updateData(BleServiceType.CpService, pwr(12345))
        store.setSelected(mapOf(BleServiceType.HrService to listOf(hr(7).key), BleServiceType.CpService to listOf(pwr(12345).key)))
        assertEquals("ANT+ 12345", store.advertiseName(26))
    }

    /**
     * Timer thread iterates while ANT+ threads update data and GATT threads (un)subscribe:
     * this threw ConcurrentModificationException on the Timer thread before.
     */
    @Test(timeout = 30_000)
    fun concurrentAccessIsSafe() {
        val store = BleDataStore<String>()
        store.updateData(BleServiceType.CpService, pwr(1))
        store.setSelected(mapOf(BleServiceType.CpService to listOf(pwr(1).key), BleServiceType.HrService to listOf(hr(1001).key)))
        val failure = AtomicReference<Throwable?>(null)
        val done = AtomicBoolean(false)
        val deadline = System.currentTimeMillis() + 3_000

        fun worker(body: (Int) -> Unit) = thread {
            var i = 0
            try {
                while (!done.get() && failure.get() == null && System.currentTimeMillis() < deadline) body(i++)
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        val threads = listOf(
                worker { i -> store.updateData(BleServiceType.CpService, pwr(1 + i % 40, i % 500)) },
                worker { i -> store.updateData(BleServiceType.HrService, hr(1000 + i % 40)) },
                worker { i -> if (i % 2 == 0) store.addSubscriber("dev${i % 20}", BleServiceType.CpService) else store.removeSubscriber("dev${(i - 1) % 20}") },
                worker { i -> store.setSelected(mapOf(BleServiceType.CpService to listOf(pwr(1 + i % 40).key), BleServiceType.HrService to listOf(hr(1000 + i % 40).key))) },
                worker { _ -> store.forEachNotification { _, _, _ -> } },
                worker { _ -> store.advertiseName(26) }
        )
        threads.forEach { it.join() }
        done.set(true)
        assertNull("concurrent access failed: ${failure.get()}", failure.get())
    }
}
