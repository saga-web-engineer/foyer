package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class RoomTimeoutTest {
    private suspend fun Room<String, String, String>.joinAndAwait(memberId: String) {
        val accepted = CompletableDeferred<Boolean>()
        offerJoin(
            Member(MemberId(memberId), memberId),
            OverflowPolicy.Unbounded.createChannel(),
            accepted,
        )
        assertTrue(accepted.await(), "$memberId の入室が拒否された")
    }

    @Test
    fun `予約した時間が経つと onTimeout が呼ばれる`() =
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
    fun `予約し直すと古いタイマーは発火しない`() =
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

            // 2 人目の入室でタイマーが張り直される
            room.joinAndAwait("second")
            testScheduler.advanceTimeBy(15_000)
            testScheduler.runCurrent()

            // 1 人目から 35 秒経っているが、張り直したので発火しない
            assertEquals(listOf("onJoin:first", "onJoin:second"), handler.calls)

            testScheduler.advanceTimeBy(15_001)
            testScheduler.runCurrent()
            assertEquals(listOf("onJoin:first", "onJoin:second", "onTimeout"), handler.calls)
        }

    @Test
    fun `cancelTimeout の後は発火しない`() =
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
            room.submit(MemberId("first"), "やめて")
            testScheduler.advanceTimeBy(60_000)
            testScheduler.runCurrent()

            assertEquals(listOf("onJoin:first", "onMessage:first:やめて"), handler.calls)
        }

    @Test
    fun `onTimeout の中で予約し直しても多重発火しない`() =
        runTest {
            // 世代番号（phaseId）が正しく進んでいないと、張り直すたびに古いタイマーが
            // 生き残って発火回数が増える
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

            // 1 秒ごとに 1 回ずつ、多重発火しない
            assertEquals(3, handler.calls.count { it == "onTimeout" })
        }

    @Test
    fun `now はタイマーと同じ時間源を返す`() =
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
