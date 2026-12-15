package uk.noammm.kav.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ZuzuPayTest {
    @Test fun choosingZuzuDoesNotFallThroughToStandardPayment() {
        val calls = mutableListOf<String>()
        routePayTap(true, zuzu = { calls += "launcher" }, standard = { calls += "standard" })
        assertEquals(listOf("launcher"), calls)
    }

    @Test fun otherProvidersKeepTheStandardPaymentPath() {
        val calls = mutableListOf<String>()
        routePayTap(false, zuzu = { calls += "launcher" }, standard = { calls += "standard" })
        assertEquals(listOf("standard"), calls)
    }
}
