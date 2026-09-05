package io.github.sagawebengineer.foyer

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OverflowPolicyTest {
    @Test
    fun `Disconnect fails the send once the buffer is full`() {
        val outbound = OverflowPolicy.Disconnect.createChannel<String>(bufferSize = 2)

        assertTrue(outbound.trySend("message 1").isSuccess)
        assertTrue(outbound.trySend("message 2").isSuccess)
        assertFalse(outbound.trySend("message 3").isSuccess)
    }

    @Test
    fun `DropOldest keeps succeeding and discards the oldest event`() =
        runTest {
            val outbound = OverflowPolicy.DropOldest.createChannel<String>(bufferSize = 2)

            assertTrue(outbound.trySend("message 1").isSuccess)
            assertTrue(outbound.trySend("message 2").isSuccess)
            assertTrue(outbound.trySend("message 3").isSuccess)

            assertEquals("message 2", outbound.receive())
            assertEquals("message 3", outbound.receive())
        }

    @Test
    fun `Unbounded never fails a send, whatever bufferSize says`() {
        val outbound = OverflowPolicy.Unbounded.createChannel<String>(bufferSize = 2)

        repeat(100) { index ->
            assertTrue(outbound.trySend("message $index").isSuccess)
        }
    }

    @Test
    fun `sending to a closed channel fails under every policy`() {
        for (policy in OverflowPolicy.entries) {
            val outbound: Channel<String> = policy.createChannel(bufferSize = 8)
            outbound.close()

            assertFalse(outbound.trySend("after close").isSuccess, "$policy did not fail")
        }
    }
}
