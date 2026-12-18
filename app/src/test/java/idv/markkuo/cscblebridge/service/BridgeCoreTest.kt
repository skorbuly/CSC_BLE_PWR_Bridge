package idv.markkuo.cscblebridge.service

import idv.markkuo.cscblebridge.service.TestDevices.hr
import idv.markkuo.cscblebridge.service.TestDevices.pwr
import idv.markkuo.cscblebridge.service.ant.AntDevice
import idv.markkuo.cscblebridge.service.ble.BleServiceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class BridgeCoreTest {
    @Test fun sameNumberDifferentSensors() {
        val core = BridgeCore(MemPrefs())
        core.start(FakeOutput(), emptyList()) {}
        for (sensor in listOf(TestDevices.bc(5), TestDevices.bsd(5))) {
            core.onData(sensor, sensor.bleType) { newConnector() }
        }
        assertEquals(2, core.devices().size)
        assertEquals(2, created.size)
    }

    class FakeConnector(private val onStop: (() -> Unit)? = null) : AntSearch {
        @Volatile var active = false
        val starts = AtomicInteger()
        @Synchronized override fun startSearch() { active = true; starts.incrementAndGet() }
        @Synchronized override fun stopSearch() { onStop?.invoke(); active = false }
    }

    class FakeOutput : BridgeOutput {
        @Volatile var lastSelected: Map<BleServiceType, List<AntDevice.Key>> = emptyMap()
        val stops = AtomicInteger()
        override fun updateData(serviceType: BleServiceType, antDevice: AntDevice) {}
        override fun setSelected(selectedDevices: Map<BleServiceType, List<AntDevice.Key>>) { lastSelected = selectedDevices }
        override fun stop() { stops.incrementAndGet() }
    }

    class MemPrefs : PreferredDeviceStore {
        val map = ConcurrentHashMap<String, Int>()
        override fun get(typeName: String): Int? = map[typeName]
        override fun set(typeName: String, deviceId: Int) { map[typeName] = deviceId }
    }

    private val created: MutableList<FakeConnector> = Collections.synchronizedList(ArrayList())
    private fun newConnector(onStop: (() -> Unit)? = null) = FakeConnector(onStop).also { created.add(it) }

    /** startup() used to call stop() after storing the callback, and stop() nulled it. */
    @Test
    fun callbackSurvivesStart() {
        val core = BridgeCore(MemPrefs())
        val calls = AtomicInteger()
        core.start(FakeOutput(), emptyList()) { calls.incrementAndGet() }

        core.select(pwr(1))

        assertEquals(1, calls.get())
    }

    @Test
    fun firstDeviceIsSelectedWithoutPreference() {
        val core = BridgeCore(MemPrefs())
        val out = FakeOutput()
        core.start(out, emptyList()) {}
        core.onData(pwr(5), BleServiceType.CpService) { newConnector() }
        core.onData(pwr(6), BleServiceType.CpService) { newConnector() }
        assertEquals(listOf(pwr(5).key), out.lastSelected[BleServiceType.CpService])
        assertEquals(listOf(pwr(5).key), core.selectedDevices()[BleServiceType.CpService])
    }

    @Test
    fun preferredDeviceIsAwaitedNotReplaced() {
        val prefs = MemPrefs().apply { set(pwr(0).typeName, 6) }
        val core = BridgeCore(prefs)
        val out = FakeOutput()
        core.start(out, emptyList()) {}
        core.onData(pwr(5), BleServiceType.CpService) { newConnector() }
        assertNull(out.lastSelected[BleServiceType.CpService])
        core.onData(pwr(6), BleServiceType.CpService) { newConnector() }
        assertEquals(listOf(pwr(6).key), out.lastSelected[BleServiceType.CpService])
    }

    @Test
    fun manualSelectionReplacesSameSensorTypeAndIsRemembered() {
        val prefs = MemPrefs()
        val core = BridgeCore(prefs)
        val out = FakeOutput()
        core.start(out, emptyList()) {}
        core.onData(pwr(5), BleServiceType.CpService) { newConnector() }
        core.onData(pwr(6), BleServiceType.CpService) { newConnector() }
        core.select(pwr(6))
        assertEquals(listOf(pwr(6).key), out.lastSelected[BleServiceType.CpService])
        assertEquals(6, prefs.get(pwr(0).typeName))
    }

    /** A new device starts one more search; stop() stops all of them. */
    @Test
    fun stopStopsAllSearches() {
        val core = BridgeCore(MemPrefs())
        val out = FakeOutput()
        val initial = newConnector()
        core.start(out, listOf(initial)) {}
        core.onData(pwr(5), BleServiceType.CpService) { newConnector() }
        assertTrue(created.all { it.active })
        core.stop()
        assertTrue(created.none { it.active })
        assertFalse(core.isSearching)
        assertEquals(1, out.stops.get())
    }

    /** A late ANT+ callback after stop() must not start a new (orphaned) search. */
    @Test
    fun lateDataAfterStopStartsNothing() {
        val core = BridgeCore(MemPrefs())
        core.start(FakeOutput(), emptyList()) {}
        core.stop()
        core.onData(pwr(5), BleServiceType.CpService) { newConnector() }
        assertTrue(created.none { it.starts.get() > 0 })
        assertTrue(core.devices().isEmpty())
    }

    /**
     * Closing an ANT+ handle can deliver a last state callback on another thread and wait for it.
     * Before, stop() held the semaphore while closing, and the callback waited for that semaphore.
     */
    @Test(timeout = 10_000)
    fun stopDoesNotDeadlockWhenCloseDeliversCallback() {
        val core = BridgeCore(MemPrefs())
        val closing = newConnector {
            thread { core.onData(hr(77), BleServiceType.HrService) { newConnector() } }.join()
        }
        core.start(FakeOutput(), listOf(closing)) {}
        core.stop()
        assertFalse(closing.active)
    }

    /** Same, but via a restart: startup() held the bridge monitor while stopping. */
    @Test(timeout = 10_000)
    fun restartDoesNotDeadlockWhenCloseDeliversCallback() {
        val core = BridgeCore(MemPrefs())
        val closing = newConnector {
            thread { core.onData(hr(78), BleServiceType.HrService) { newConnector() } }.join()
        }
        core.start(FakeOutput(), listOf(closing)) {}
        core.start(FakeOutput(), emptyList()) {}
        assertTrue(core.isSearching)
        core.stop()
        assertTrue(created.none { it.active })
    }

    /** Many ANT+ threads + UI + start/stop cycles: no exception, no deadlock, no search left running. */
    @Test(timeout = 60_000)
    fun concurrentLifecycleIsSafe() {
        val core = BridgeCore(MemPrefs())
        val failure = AtomicReference<Throwable?>(null)
        val ids = AtomicInteger(1)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)

        fun worker(body: () -> Unit) = thread {
            try {
                while (running.get() && failure.get() == null) {
                    body()
                    // Real ANT+ callbacks come a few times per second; without a pause the
                    // workers starve the thread that starts/stops the bridge.
                    java.util.concurrent.locks.LockSupport.parkNanos(100_000)
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }

        core.start(FakeOutput(), listOf(newConnector())) {
            core.devices().forEach { it.deviceId }
            core.selectedDevices().values.forEach { list -> list.forEach { it } }
        }
        val workers = listOf(
                worker { core.onData(pwr(ids.incrementAndGet() % 200), BleServiceType.CpService) { newConnector() } },
                worker { core.onData(hr(1000 + ids.incrementAndGet() % 200), BleServiceType.HrService) { newConnector() } },
                worker { core.select(pwr(ids.get() % 200)) },
                worker { core.selectedDevices().values.forEach { list -> list.forEach { it } } }
        )
        repeat(50) {
            core.start(FakeOutput(), listOf(newConnector(), newConnector())) {}
            Thread.sleep(5)
            core.stop()
        }
        running.set(false)
        workers.forEach { it.join() }
        core.stop()

        assertNull("concurrent lifecycle failed: ${failure.get()}", failure.get())
        synchronized(created) { assertTrue(created.none { it.active }) }
    }
}
