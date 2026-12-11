package me.meiser79.intercomsatellite

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * The check every 20 seconds spares the battery away from home: kiosks behind the relay only while
 * the app is on screen, kiosks on the home network not at all on mobile data alone.
 */
class RegularCheckTest {
    private lateinit var engine: Engine

    @Before
    fun setup() {
        val config = mock(Config::class.java)
        `when`(config.key()).thenReturn("shared")
        `when`(config.id()).thenReturn("phone")
        engine = Engine(null, TestMessages(), config, {}, mock(AudioPipe::class.java))
        engine.running = true
    }

    @After
    fun tearDown() {
        engine.running = false
        engine.io.shutdownNow()
        engine.timer.shutdownNow()
    }

    private fun peer(host: String, viaRelay: Boolean, ready: Boolean): Peer {
        val p = Peer(host, 1, false)
        p.viaRelay = viaRelay
        p.ready = ready
        p.status = if (ready) Peer.Status.READY else Peer.Status.CHECKING
        engine.peers[p.addressKey()] = p
        return p
    }

    @Test
    fun kiosksBehindTheRelayAreCheckedOnlyOnScreen() {
        val relayed = peer("10.0.0.5", true, true)
        engine.tick(true)
        assertFalse(checked(relayed))
        assertTrue(relayed.ready)

        engine.setVisible(true)
        assertTrue("coming on screen checks them at once", checked(relayed))
        relayed.checked = 0
        engine.tick(true)
        assertTrue(checked(relayed))

        engine.setVisible(false)
        relayed.checked = 0
        engine.tick(true)
        assertFalse(checked(relayed))
    }

    @Test
    fun onMobileDataTheHomeKiosksAreNotTried() {
        val home = peer("10.0.0.6", false, true)
        engine.tick(false)
        assertFalse(checked(home))
        assertFalse(home.ready)
        assertEquals(Peer.Status.UNREACHABLE, home.status)

        engine.tick(true)
        assertTrue("on a local network they are tried again", checked(home))
    }

    private companion object {
        /** Whether a check of the peer started within a moment; each check stamps it first. */
        fun checked(p: Peer): Boolean {
            var i = 0
            while (i < 20 && p.checked == 0L) {
                Thread.sleep(25)
                i++
            }
            return p.checked != 0L
        }
    }
}
