package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoomJoinTest {
    @Test
    fun `a true from accepts admits the member and calls onJoin`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
            val room =
                Room<String, String, String>(
                    parentScope = backgroundScope,
                    handler = handler,
                    timeSource = { testScheduler.currentTime },
                )

            val accepted =
                room.join(
                    Member(MemberId("first"), "first"),
                    OverflowPolicy.Unbounded.createChannel(),
                )

            assertTrue(accepted)
            assertEquals(listOf("onJoin:first"), handler.calls)
        }

    @Test
    fun `a false from accepts refuses the member and skips onJoin`() =
        runTest {
            val handler = TestRoomHandler(capacity = 1)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )
            room.join(
                Member(MemberId("first"), "first"),
                OverflowPolicy.Unbounded.createChannel(),
            )

            val accepted =
                room.join(
                    Member(MemberId("second"), "second"),
                    OverflowPolicy.Unbounded.createChannel(),
                )

            assertFalse(accepted)
            assertEquals(listOf("onJoin:first"), handler.calls)
        }

    @Test
    fun `the roster keeps join order`() =
        runTest {
            val handler = TestRoomHandler(capacity = 3)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            for (id in listOf("first", "second", "third")) {
                room.join(Member(MemberId(id), id), OverflowPolicy.Unbounded.createChannel())
            }

            assertEquals(
                listOf(
                    listOf("first"),
                    listOf("first", "second"),
                    listOf("first", "second", "third"),
                ),
                handler.rosterSnapshots,
            )
        }

    @Test
    fun `the roster already contains the member inside onJoin`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.join(
                Member(MemberId("first"), "first"),
                OverflowPolicy.Unbounded.createChannel(),
            )

            assertEquals(listOf(listOf("first")), handler.rosterSnapshots)
        }

    @Test
    fun `the roster no longer contains the member inside onLeave`() =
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
            handler.rosterSnapshots.clear()

            room.leave(MemberId("first"))
            testScheduler.runCurrent()

            assertEquals(listOf("onLeave:first"), handler.calls.takeLast(1))
            assertEquals(listOf(listOf("second")), handler.rosterSnapshots)
        }

    @Test
    fun `leaving twice calls onLeave once`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )
            room.join(
                Member(MemberId("first"), "first"),
                OverflowPolicy.Unbounded.createChannel(),
            )

            room.leave(MemberId("first"))
            room.leave(MemberId("first"))
            testScheduler.runCurrent()

            assertEquals(listOf("onJoin:first", "onLeave:first"), handler.calls)
        }

    @Test
    fun `a message from someone not on the roster does not call onMessage`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.submit(MemberId("unknown"), "hello")
            testScheduler.runCurrent()

            assertEquals(emptyList(), handler.calls)
        }

    @Test
    fun `concurrent joins beyond capacity still respect the limit`() =
        runTest {
            val handler = TestRoomHandler(capacity = 5)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            // UNDISPATCHED queues all 100 before the actor runs
            val results =
                (1..100).map { index ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        room.join(
                            Member(MemberId("member-$index"), "$index"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }

            assertEquals(5, results.count { it.await() })
        }
}
