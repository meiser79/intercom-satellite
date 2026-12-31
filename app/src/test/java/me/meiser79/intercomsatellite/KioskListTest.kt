package me.meiser79.intercomsatellite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The list is computed from its sources; a kiosk leaves it only when no source names it. */
class KioskListTest {
    private val list = KioskList { "phone" }
    private val peers = HashMap<String, Peer>()
    private val home = Endpoint("10.0.0.5", 2324, false)
    private val atHome = Sighting("kitchen", "Kitchen", home)

    private fun reconcile(): List<Peer> = list.reconcile(peers)

    @Test
    fun aKioskFoundAndNamedByTheRelayIsListedOnce() {
        list.found("ks-kitchen", atHome, 0)
        list.relayList(listOf(atHome))
        reconcile()
        assertEquals(1, peers.size)
        val p = peers["kitchen"]!!
        assertEquals(home, p.direct)
        assertEquals(home.copy(relay = true), p.relayed)
        assertFalse("found on the network, it starts direct", p.viaRelay)
    }

    @Test
    fun aKioskOnlyTheRelayNamesStartsOnTheRelay() {
        list.relayList(listOf(atHome))
        val added = reconcile()
        val p = peers["kitchen"]!!
        assertEquals(listOf(p), added)
        assertTrue(p.viaRelay)
        assertEquals("its address at home is tried directly too", home, p.direct)
    }

    @Test
    fun aKioskSilentOnTheNetworkStaysWhileTheRelayNamesIt() {
        list.found("ks-kitchen", atHome, 0)
        list.relayList(listOf(atHome))
        reconcile()
        val p = peers["kitchen"]!!
        assertTrue(list.direct(home, false, Engine.STALE_MS + 1, Engine.STALE_MS))
        reconcile()
        assertSame(p, peers["kitchen"])
    }

    @Test
    fun theServicesAtAnAddressAreTheOnesResolvedThere() {
        list.found("ks-kitchen", atHome, 0)
        list.found("ks-hall", Sighting("hall", "Hall", Endpoint("10.0.0.6", 2324, false)), 0)
        assertEquals(listOf("ks-kitchen"), list.servicesAt(home))
        // Resolved again elsewhere, as by the gateway once the kiosk left home.
        list.found("ks-kitchen", Sighting("kitchen", "Kitchen", Endpoint("10.0.0.2", 2330, false)), 1)
        assertTrue(list.servicesAt(home).isEmpty())
    }

    @Test
    fun aKioskSilentOnTheNetworkLeavesWithoutAnotherSource() {
        list.found("ks-kitchen", atHome, 0)
        reconcile()
        assertFalse("seen recently", list.direct(home, false, 1000, Engine.STALE_MS))
        assertTrue(list.direct(home, false, Engine.STALE_MS + 1, Engine.STALE_MS))
        reconcile()
        assertTrue(peers.isEmpty())
    }

    @Test
    fun anAnswerCountsAsSeenOnTheNetwork() {
        list.found("ks-kitchen", atHome, 0)
        list.direct(home, true, Engine.STALE_MS, Engine.STALE_MS)
        assertFalse(list.direct(home, false, Engine.STALE_MS + 1000, Engine.STALE_MS))
    }

    @Test
    fun theRelaysListStaysUntilTheGatewaySendsAnother() {
        list.relayList(listOf(atHome))
        reconcile()
        list.relayList(emptyList())
        reconcile()
        assertTrue(peers.isEmpty())
    }

    @Test
    fun aKioskAtANewAddressIsListedOnceThere() {
        list.found("ks-kitchen", atHome, 0)
        reconcile()
        val p = peers["kitchen"]!!
        val moved = Endpoint("10.0.0.9", 2324, false)
        list.found("ks-kitchen", Sighting("kitchen", "Kitchen", moved), 0)
        reconcile()
        assertEquals(1, peers.size)
        assertSame(p, peers["kitchen"])
        assertEquals(moved, p.direct)
        assertEquals("its old address is gone, so is its path there", "10.0.0.9", p.host)
    }

    @Test
    fun anAddressAddedByHandJoinsItsKioskOnceItAnswers() {
        val added = Endpoint("10.0.0.7", 2324, false)
        list.addManual(added)
        reconcile()
        val p = peers[KioskList.ADDRESS + added.key()]!!
        assertTrue(p.manual)
        p.id = "door"
        assertTrue(list.answered(added, "door"))
        list.relayList(listOf(Sighting("door", "Door", added)))
        reconcile()
        assertEquals(1, peers.size)
        assertSame(p, peers["door"])
        assertTrue(p.manual)
        assertNotNull(p.relayed)
    }

    @Test
    fun anAddressAddedByHandStaysWhenSilentAndLeavesWhenRemoved() {
        val added = Endpoint("10.0.0.7", 2324, false)
        list.addManual(added)
        reconcile()
        assertFalse(list.direct(added, false, Engine.STALE_MS * 10, Engine.STALE_MS))
        reconcile()
        val p = peers.values.single()
        list.removeManual(p)
        reconcile()
        assertTrue(peers.isEmpty())
    }

    @Test
    fun thePhoneItselfIsNeverListed() {
        list.found("ks-phone", Sighting("phone", "Phone", home), 0)
        list.relayList(listOf(Sighting("phone", "Phone", home)))
        val added = Endpoint("10.0.0.8", 2324, false)
        list.addManual(added)
        list.answered(added, "phone")
        reconcile()
        assertTrue(peers.isEmpty())
        assertEquals(0, list.relayCount())
    }

    @Test
    fun aKioskWithoutTheRelayTurnsToItsDirectPath() {
        list.relayList(listOf(atHome))
        reconcile()
        val p = peers["kitchen"]!!
        assertTrue(p.viaRelay)
        list.found("ks-kitchen", atHome, 0)
        list.relayList(emptyList())
        reconcile()
        assertSame(p, peers["kitchen"])
        assertFalse(p.viaRelay)
    }
}
