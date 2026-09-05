package io.github.sagawebengineer.foyer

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
        assertTrue(
            join(Member(MemberId(memberId), memberId), outbound),
            "$memberId was refused",
        )
    }

    @Test
    fun `broadcast reaches everyone on the roster`() =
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

            room.submit(MemberId("first"), "to everyone")
            testScheduler.runCurrent()

            assertEquals("to everyone", firstOutbound.receive())
            assertEquals("to everyone", secondOutbound.receive())
        }

    @Test
    fun `broadcast with a predicate reaches only the members it selects`() =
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

            room.submit(MemberId("first"), "to the others")
            testScheduler.runCurrent()

            assertEquals("to the others", secondOutbound.receive())
            assertTrue(firstOutbound.tryReceive().isFailure)
        }

    @Test
    fun `send reaches only the member it names`() =
        runTest {
            val firstOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val secondOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onMessageAction = { sender, message -> sendTo(sender.id, "reply:$message") },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first", firstOutbound)
            room.joinAndAwait("second", secondOutbound)

            room.submit(MemberId("first"), "hello")
            testScheduler.runCurrent()

            assertEquals("reply:hello", firstOutbound.receive())
            assertTrue(secondOutbound.tryReceive().isFailure)
        }

    @Test
    fun `a member whose outbound is closed is treated as having left`() =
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

            room.submit(MemberId("first"), "to everyone")
            testScheduler.runCurrent()

            assertEquals(
                listOf(
                    "onJoin:first",
                    "onJoin:second",
                    "onMessage:first:to everyone",
                    "onLeave:second",
                ),
                handler.calls,
            )
        }

    @Test
    fun `under Disconnect an overflowing member is treated as having left`() =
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

            room.submit(MemberId("first"), "message 1")
            room.submit(MemberId("first"), "message 2")
            testScheduler.runCurrent()

            assertEquals("onLeave:slow", handler.calls.last())
        }

    @Test
    fun `under DropOldest an overflowing member stays in the room`() =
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

            room.submit(MemberId("first"), "message 1")
            room.submit(MemberId("first"), "message 2")
            testScheduler.runCurrent()

            assertEquals(
                listOf(
                    "onJoin:first",
                    "onJoin:slow",
                    "onMessage:first:message 1",
                    "onMessage:first:message 2",
                ),
                handler.calls,
            )
            assertEquals("message 2", slowOutbound.receive())
        }

    @Test
    fun `send to someone not on the roster does nothing`() =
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

            room.submit(MemberId("first"), "nobody")
            testScheduler.runCurrent()

            assertEquals(listOf("onJoin:first", "onMessage:first:nobody"), handler.calls)
            assertTrue(firstOutbound.tryReceive().isFailure)
        }
}
