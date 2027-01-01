package io.github.ccch1mneyyy.dsh_app.phone

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bridge uid fence. Regression for the root-runtime bug where the engine's relay runs as a
 * real uid 0 (not the app uid it held under PRoot), so the old `uid != myUid` check rejected every
 * engine connection — `refused a connection from uid 0` → `phone bridge unreachable` in a loop,
 * silently breaking phone control and spamming the log. The fence must admit this app's own uid
 * AND root (the engine/relay), and refuse any other uid.
 */
class PhoneBridgePeerFenceTest {
    private val appUid = 10460 // e.g. u0_a460, the DSH Go app

    @Test fun admitsTheAppItself() {
        assertTrue(PhoneBridge.enginePeerAllowed(appUid, appUid))
    }

    @Test fun admitsRootEngineRelay() {
        // The root-runtime engine and its relay are uid 0; the fix is that this is allowed.
        assertTrue(PhoneBridge.enginePeerAllowed(0, appUid))
    }

    @Test fun refusesUnrelatedAppUids() {
        for (other in intArrayOf(1000, 1001, 2000, 10461, 10_000, 99_999)) {
            assertFalse("uid $other must be refused", PhoneBridge.enginePeerAllowed(other, appUid))
        }
    }

    @Test fun rootAppItselfStillWorks() {
        // Defensive: if this ever runs as root (myUid 0) the fence must not misfire, and a normal
        // app-uid peer is no longer this app's uid, so it is refused (myUid 0 != appUid).
        assertTrue(PhoneBridge.enginePeerAllowed(0, 0))
        assertFalse(PhoneBridge.enginePeerAllowed(appUid, 0))
    }
}
