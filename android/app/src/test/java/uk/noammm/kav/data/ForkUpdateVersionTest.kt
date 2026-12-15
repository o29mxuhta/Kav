package uk.noammm.kav.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForkUpdateVersionTest {
    @Test fun upstreamPatchVersionDoesNotGetComparedWithAnOldForkCounter() {
        assertTrue(Updates.isNewer("5.4.1-fork.10", "5.4-fork.9"))
        assertTrue(Updates.isNewer("5.4.1-fork.10", "5.4-fork.9-walk-distance"))
        assertFalse(Updates.isNewer("5.4-fork.9", "5.4.1-fork.10"))
    }

    @Test fun forkCountersStayNumericWithinTheSameBase() {
        assertTrue(Updates.isNewer("5.4-fork.10", "5.4-fork.9"))
        assertTrue(Updates.isNewer("5.4.1-fork.11", "5.4.1-fork.10"))
        assertFalse(Updates.isNewer("5.4.1-fork.10", "5.4.1-fork.10"))
    }
}
