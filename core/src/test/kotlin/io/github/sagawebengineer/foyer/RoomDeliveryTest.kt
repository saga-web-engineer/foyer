package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RoomDeliveryTest {
    private suspend fun Room<String, String, String>.joinAndAwait(
        memberId: String,
        outbound: Channel<String>,
    ) {
        val accepted = CompletableDeferred<Boolean>()
        offerJoin(Member(MemberId(memberId), memberId), outbound, accepted)
        assertTrue(accepted.await(), "$memberId の入室が拒否された")
    }

    @Test
    fun `broadcast は名簿の全員に届く`() =
        runTest {
            val firstOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val secondOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onMessageAction = { _, message -> broadcastToAll(message) },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first", firstOutbound)
            room.joinAndAwait("second", secondOutbound)

            room.submit(MemberId("first"), "みんなへ")
            testScheduler.runCurrent()

            assertEquals("みんなへ", firstOutbound.receive())
            assertEquals("みんなへ", secondOutbound.receive())
        }

    @Test
    fun `述語つき broadcast は条件に合う参加者にだけ届く`() =
        runTest {
            val firstOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val secondOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onMessageAction = { sender, message ->
                        broadcastTo(message) { it.id != sender.id }
                    },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first", firstOutbound)
            room.joinAndAwait("second", secondOutbound)

            room.submit(MemberId("first"), "自分以外へ")
            testScheduler.runCurrent()

            assertEquals("自分以外へ", secondOutbound.receive())
            assertTrue(firstOutbound.tryReceive().isFailure)
        }

    @Test
    fun `send は指定した参加者にだけ届く`() =
        runTest {
            val firstOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val secondOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onMessageAction = { sender, message -> sendTo(sender.id, "返信:$message") },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first", firstOutbound)
            room.joinAndAwait("second", secondOutbound)

            room.submit(MemberId("first"), "こんにちは")
            testScheduler.runCurrent()

            assertEquals("返信:こんにちは", firstOutbound.receive())
            assertTrue(secondOutbound.tryReceive().isFailure)
        }

    @Test
    fun `送信先が閉じている参加者は離脱として扱われる`() =
        runTest {
            val firstOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val secondOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onMessageAction = { _, message -> broadcastToAll(message) },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first", firstOutbound)
            room.joinAndAwait("second", secondOutbound)
            secondOutbound.close()

            room.submit(MemberId("first"), "みんなへ")
            testScheduler.runCurrent()

            assertEquals(
                listOf("onJoin:first", "onJoin:second", "onMessage:first:みんなへ", "onLeave:second"),
                handler.calls,
            )
        }

    @Test
    fun `Disconnect ではバッファが溢れた参加者が離脱として扱われる`() =
        runTest {
            val firstOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val slowOutbound = OverflowPolicy.Disconnect.createChannel<String>(bufferSize = 1)
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onMessageAction = { _, message -> broadcastToAll(message) },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first", firstOutbound)
            room.joinAndAwait("slow", slowOutbound)

            // 1 通目はバッファに収まる。誰も受信しないので 2 通目で溢れる
            room.submit(MemberId("first"), "1 通目")
            room.submit(MemberId("first"), "2 通目")
            testScheduler.runCurrent()

            assertEquals("onLeave:slow", handler.calls.last())
        }

    @Test
    fun `DropOldest ではバッファが溢れても離脱にならない`() =
        runTest {
            val firstOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val slowOutbound = OverflowPolicy.DropOldest.createChannel<String>(bufferSize = 1)
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onMessageAction = { _, message -> broadcastToAll(message) },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first", firstOutbound)
            room.joinAndAwait("slow", slowOutbound)

            room.submit(MemberId("first"), "1 通目")
            room.submit(MemberId("first"), "2 通目")
            testScheduler.runCurrent()

            assertEquals(
                listOf(
                    "onJoin:first",
                    "onJoin:slow",
                    "onMessage:first:1 通目",
                    "onMessage:first:2 通目",
                ),
                handler.calls,
            )
            assertEquals("2 通目", slowOutbound.receive())
        }

    @Test
    fun `名簿にいない参加者への send は何も起きない`() =
        runTest {
            val firstOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onMessageAction = { _, message -> sendTo(MemberId("unknown"), message) },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first", firstOutbound)

            room.submit(MemberId("first"), "宛先なし")
            testScheduler.runCurrent()

            assertEquals(listOf("onJoin:first", "onMessage:first:宛先なし"), handler.calls)
            assertTrue(firstOutbound.tryReceive().isFailure)
        }
}
