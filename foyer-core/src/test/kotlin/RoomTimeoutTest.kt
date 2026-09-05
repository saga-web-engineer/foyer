package io.github.sagawebengineer.foyer

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class RoomTimeoutTest {
    private suspend fun Room<String, String, String>.joinAndAwait(memberId: String) {
        assertTrue(
            join(Member(MemberId(memberId), memberId), OverflowPolicy.Unbounded.createChannel()),
            "$memberId was refused",
        )
    }

    @Test
    fun `onTimeout fires once the scheduled duration passes`() =
        runTest {
            val handler =
                TestRoomHandler(capacity = 2, onJoinAction = { schedule(30.seconds) })
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first")

            testScheduler.advanceTimeBy(29_999)
            testScheduler.runCurrent()
            assertEquals(listOf("onJoin:first"), handler.calls)

            testScheduler.advanceTimeBy(2)
            testScheduler.runCurrent()
            assertEquals(listOf("onJoin:first", "onTimeout"), handler.calls)
        }

    @Test
    fun `rescheduling stops the previous timer from firing`() =
        runTest {
            val handler =
                TestRoomHandler(capacity = 3, onJoinAction = { schedule(30.seconds) })
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first")
            testScheduler.advanceTimeBy(20_000)
            testScheduler.runCurrent()

            room.joinAndAwait("second")
            testScheduler.advanceTimeBy(15_000)
            testScheduler.runCurrent()

            assertEquals(listOf("onJoin:first", "onJoin:second"), handler.calls)

            testScheduler.advanceTimeBy(15_001)
            testScheduler.runCurrent()
            assertEquals(listOf("onJoin:first", "onJoin:second", "onTimeout"), handler.calls)
        }

    @Test
    fun `nothing fires after cancelTimeout`() =
        runTest {
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onJoinAction = { schedule(30.seconds) },
                    onMessageAction = { _, _ -> cancelSchedule() },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first")
            room.submit(MemberId("first"), "stop")
            testScheduler.advanceTimeBy(60_000)
            testScheduler.runCurrent()

            assertEquals(listOf("onJoin:first", "onMessage:first:stop"), handler.calls)
        }

    @Test
    fun `rescheduling inside onTimeout does not fire twice`() =
        runTest {
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onJoinAction = { schedule(1.seconds) },
                    onTimeoutAction = { schedule(1.seconds) },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first")
            testScheduler.advanceTimeBy(3_500)
            testScheduler.runCurrent()

            assertEquals(3, handler.calls.count { it == "onTimeout" })
        }

    @Test
    fun `now reads the same time source as the timers`() =
        runTest {
            val observed = mutableListOf<Long>()
            val handler =
                TestRoomHandler(
                    capacity = 2,
                    onJoinAction = {
                        observed += currentTime()
                        schedule(10.seconds)
                    },
                    onTimeoutAction = { observed += currentTime() },
                )
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.joinAndAwait("first")
            testScheduler.advanceTimeBy(10_001)
            testScheduler.runCurrent()

            assertEquals(listOf(0L, 10_000L), observed)
        }
}
