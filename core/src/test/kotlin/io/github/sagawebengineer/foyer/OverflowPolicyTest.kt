package io.github.sagawebengineer.foyer

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OverflowPolicyTest {
    @Test
    fun `Disconnect はバッファが埋まると送信に失敗する`() {
        val outbound = OverflowPolicy.Disconnect.createChannel<String>(bufferSize = 2)

        assertTrue(outbound.trySend("1 通目").isSuccess)
        assertTrue(outbound.trySend("2 通目").isSuccess)
        assertFalse(outbound.trySend("3 通目").isSuccess)
    }

    @Test
    fun `DropOldest はバッファが埋まっても成功し古いものが捨てられる`() =
        runTest {
            val outbound = OverflowPolicy.DropOldest.createChannel<String>(bufferSize = 2)

            assertTrue(outbound.trySend("1 通目").isSuccess)
            assertTrue(outbound.trySend("2 通目").isSuccess)
            assertTrue(outbound.trySend("3 通目").isSuccess)

            assertEquals("2 通目", outbound.receive())
            assertEquals("3 通目", outbound.receive())
        }

    @Test
    fun `Unbounded は bufferSize を超えても送信に失敗しない`() {
        val outbound = OverflowPolicy.Unbounded.createChannel<String>(bufferSize = 2)

        repeat(100) { index ->
            assertTrue(outbound.trySend("$index 通目").isSuccess)
        }
    }

    @Test
    fun `閉じた Channel への送信はどの方針でも失敗する`() {
        for (policy in OverflowPolicy.entries) {
            val outbound: Channel<String> = policy.createChannel(bufferSize = 8)
            outbound.close()

            assertFalse(outbound.trySend("閉じた後").isSuccess, "$policy で失敗しなかった")
        }
    }
}
