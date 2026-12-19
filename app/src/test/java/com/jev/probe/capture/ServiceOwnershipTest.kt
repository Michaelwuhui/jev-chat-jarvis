package com.jev.probe.capture

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Two installed accessibility service components (and a reconnect while the old
 * instance is still alive) must never leave two owners driving the overlay.
 */
class ServiceOwnershipTest {

    @Before fun setup() = ServiceOwnership.reset()

    @After fun cleanup() = ServiceOwnership.reset()

    @Test fun firstClaimIsNotATakeover() {
        val a = Any()
        var stoodDown = 0
        assertFalse(ServiceOwnership.claim(a) { stoodDown++ })
        assertTrue(ServiceOwnership.isOwner(a))
        assertEquals(0, stoodDown)
    }

    @Test fun secondClaimStandsTheFirstInstanceDownOnce() {
        val a = Any()
        val b = Any()
        var aStoodDown = 0
        ServiceOwnership.claim(a) { aStoodDown++ }
        assertTrue(ServiceOwnership.claim(b) { fail("second owner must not be stood down") })
        assertEquals("the previous owner must release the overlay exactly once", 1, aStoodDown)
        assertFalse(ServiceOwnership.isOwner(a))
        assertTrue(ServiceOwnership.isOwner(b))
        assertSame(b, ServiceOwnership.activeToken())
    }

    @Test fun reconnectingTheSameInstanceIsNotATakeover() {
        val a = Any()
        var stoodDown = 0
        ServiceOwnership.claim(a) { stoodDown++ }
        assertFalse(ServiceOwnership.claim(a) { stoodDown++ })
        assertEquals(0, stoodDown)
        assertTrue(ServiceOwnership.isOwner(a))
    }

    @Test fun releasingAFormerOwnerDoesNotClearTheCurrentOne() {
        val a = Any()
        val b = Any()
        ServiceOwnership.claim(a) {}
        ServiceOwnership.claim(b) {}
        ServiceOwnership.release(a)
        assertTrue(ServiceOwnership.isOwner(b))
        ServiceOwnership.release(b)
        assertNull(ServiceOwnership.activeToken())
        assertFalse(ServiceOwnership.isOwner(b))
    }

    @Test fun aFailingStandDownDoesNotBreakTheTakeover() {
        val a = Any()
        val b = Any()
        ServiceOwnership.claim(a) { throw IllegalStateException("already destroyed") }
        assertTrue(ServiceOwnership.claim(b) {})
        assertTrue(ServiceOwnership.isOwner(b))
    }
}
