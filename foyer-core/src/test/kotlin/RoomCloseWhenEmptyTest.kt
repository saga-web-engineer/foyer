package io.github.sagawebengineer.foyer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

class RoomCloseWhenEmptyTest {
    @Test
    fun `the room closes once the last member leaves`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )
            for (id in listOf("first", "second")) {
                room.join(Member(MemberId(id), id), OverflowPolicy.Unbounded.createChannel())
            }

            room.leave(MemberId("first"))
            testScheduler.runCurrent()
            assertFalse(room.isClosed)

            room.leave(MemberId("second"))
            testScheduler.runCurrent()
            assertTrue(room.isClosed)
            assertEquals(
                listOf("onJoin:first", "onJoin:second", "onLeave:first", "onLeave:second"),
                handler.calls,
            )
        }

    @Test
    fun `closeWhenEmpty false keeps an empty room open`() =
        runTest {
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    TestRoomHandler(capacity = 2),
                    { testScheduler.currentTime },
                    closeWhenEmpty = false,
                )
            room.join(Member(MemberId("first"), "first"), OverflowPolicy.Unbounded.createChannel())

            room.leave(MemberId("first"))
            testScheduler.runCurrent()

            assertFalse(room.isClosed)
            assertTrue(
                room.join(
                    Member(MemberId("second"), "second"),
                    OverflowPolicy.Unbounded.createChannel(),
                ),
            )
        }

    @Test
    fun `a room emptied by a failed delivery closes too`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )
            val outbound = OverflowPolicy.Unbounded.createChannel<String>()
            room.join(Member(MemberId("first"), "first"), outbound)
            outbound.close()

            handler.broadcastToAll("hello")
            testScheduler.runCurrent()

            assertTrue(room.isClosed)
            assertEquals(listOf("onJoin:first", "onLeave:first"), handler.calls)
        }

    @Test
    fun `calling closeRoom in onLeave of the last member is harmless`() =
        runTest {
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onLeaveAction = { close() },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )
            room.join(Member(MemberId("first"), "first"), OverflowPolicy.Unbounded.createChannel())

            room.leave(MemberId("first"))
            testScheduler.runCurrent()

            assertTrue(room.isClosed)
            assertEquals(listOf("onJoin:first", "onLeave:first"), handler.calls)
        }

    @Test
    fun `the next member after a room empties gets a new room`() =
        runTest {
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 2) }
            val firstRoom =
                matchmaker.assign(
                    Member(MemberId("first"), "first"),
                    OverflowPolicy.Unbounded.createChannel(),
                )

            firstRoom.leave(MemberId("first"))
            testScheduler.runCurrent()
            val secondRoom =
                matchmaker.assign(
                    Member(MemberId("second"), "second"),
                    OverflowPolicy.Unbounded.createChannel(),
                )

            assertTrue(firstRoom.isClosed)
            assertNotSame(firstRoom, secondRoom)
        }

    @Test
    fun `Matchmaker passes closeWhenEmpty false on to its rooms`() =
        runTest {
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                    closeWhenEmpty = false,
                ) { TestRoomHandler(capacity = 2) }
            val firstRoom =
                matchmaker.assign(
                    Member(MemberId("first"), "first"),
                    OverflowPolicy.Unbounded.createChannel(),
                )

            firstRoom.leave(MemberId("first"))
            testScheduler.runCurrent()
            val secondRoom =
                matchmaker.assign(
                    Member(MemberId("second"), "second"),
                    OverflowPolicy.Unbounded.createChannel(),
                )

            assertFalse(firstRoom.isClosed)
            assertEquals(firstRoom, secondRoom)
        }
}
