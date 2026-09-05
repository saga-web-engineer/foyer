package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class RoomCloseTest {
    @Test
    fun `submit and leave both fail after closeRoom`() =
        runTest {
            val handler =
                TestRoomHandler(capacity = 2, onMessageAction = { _, _ -> close() })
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

            room.submit(MemberId("first"), "close")
            testScheduler.runCurrent()

            assertTrue(room.isClosed)
            assertFalse(room.submit(MemberId("first"), "still alive?"))
            assertFalse(room.leave(MemberId("first")))
        }

    @Test
    fun `closeRoom closes the outbound channels`() =
        runTest {
            val outbound: Channel<String> = OverflowPolicy.Unbounded.createChannel()
            val handler =
                TestRoomHandler(capacity = 2, onMessageAction = { _, _ -> close() })
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.join(Member(MemberId("first"), "first"), outbound)

            room.submit(MemberId("first"), "close")
            testScheduler.runCurrent()

            assertFalse(outbound.trySend("after close").isSuccess)
        }

    @Test
    fun `closeRoom completes the job, pending timer and all`() =
        runTest {
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onJoinAction = { schedule(30.seconds) },
                    onMessageAction = { _, _ -> close() },
                )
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

            room.submit(MemberId("first"), "close")
            testScheduler.runCurrent()

            assertTrue(room.job.isCompleted)
        }

    @Test
    fun `a join left in the queue at shutdown is refused`() =
        runTest {
            val handler =
                TestRoomHandler(capacity = 5, onMessageAction = { _, _ -> close() })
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

            room.submit(MemberId("first"), "close")
            // UNDISPATCHED queues the join before the actor gets to close
            val pending =
                async(start = CoroutineStart.UNDISPATCHED) {
                    room.join(
                        Member(MemberId("late"), "late"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }

            testScheduler.runCurrent()

            assertFalse(pending.await())
        }

    @Test
    fun `a throwing handler does not take other rooms down with it`() =
        runTest {
            val thrown = mutableListOf<Throwable>()
            val supervisor =
                backgroundScope +
                    SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) +
                    CoroutineExceptionHandler { _, cause -> thrown += cause }

            val failingHandler =
                TestRoomHandler(
                    capacity = 2,
                    onMessageAction = { _, _ -> error("the handler is broken") },
                )
            val failingRoom =
                Room<String, String, String>(
                    supervisor,
                    failingHandler,
                    { testScheduler.currentTime },
                )
            val healthyHandler = TestRoomHandler(capacity = 2)
            val healthyRoom =
                Room<String, String, String>(
                    supervisor,
                    healthyHandler,
                    { testScheduler.currentTime },
                )

            for (room in listOf(failingRoom, healthyRoom)) {
                room.join(
                    Member(MemberId("first"), "first"),
                    OverflowPolicy.Unbounded.createChannel(),
                )
            }

            failingRoom.submit(MemberId("first"), "break")
            testScheduler.runCurrent()

            assertTrue(failingRoom.job.isCompleted)
            assertFalse(healthyRoom.job.isCompleted)
            assertTrue(healthyRoom.submit(MemberId("first"), "still alive"))
            assertEquals(listOf("the handler is broken"), thrown.map { it.message })
        }

    @Test
    fun `a room cancelled before startup refuses a join instead of hanging`() =
        runTest {
            val cancelledScope = CoroutineScope(backgroundScope.coroutineContext + Job())
            cancelledScope.cancel()

            val room =
                Room<String, String, String>(
                    cancelledScope,
                    TestRoomHandler(capacity = 2),
                    { testScheduler.currentTime },
                )

            assertFalse(
                room.join(
                    Member(MemberId("first"), "first"),
                    OverflowPolicy.Unbounded.createChannel(),
                ),
            )
            assertTrue(room.isClosed)
        }
}
