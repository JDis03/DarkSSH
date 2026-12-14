package com.darkssh.client.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalBridgeNetworkLossCorrelationTest {
    @Test
    fun `disconnect a moment before the network loss is correlated`() {
        assertTrue(TerminalBridge.isCorrelatedNetworkLoss(0L))
        assertTrue(TerminalBridge.isCorrelatedNetworkLoss(66L))
        assertTrue(TerminalBridge.isCorrelatedNetworkLoss(TerminalBridge.NETWORK_LOSS_CORRELATION_MS))
    }

    @Test
    fun `old disconnect is not correlated with a later network loss, whatever its reason`() {
        assertFalse(TerminalBridge.isCorrelatedNetworkLoss(TerminalBridge.NETWORK_LOSS_CORRELATION_MS + 1))
        assertFalse(TerminalBridge.isCorrelatedNetworkLoss(3 * 60 * 60_000L))
    }

    @Test
    fun `clock going backwards is not correlated`() {
        assertFalse(TerminalBridge.isCorrelatedNetworkLoss(-1L))
    }
}
