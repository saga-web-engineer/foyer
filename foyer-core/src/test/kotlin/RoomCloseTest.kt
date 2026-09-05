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
    fun `closeRoom の後は submit も leave も失敗する`() =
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
                Member(MemberId("first"), "いちばん"),
                OverflowPolicy.Unbounded.createChannel(),
            )

            room.submit(MemberId("first"), "閉じて")
            testScheduler.runCurrent()

            assertTrue(room.isClosed)
            assertFalse(room.submit(MemberId("first"), "まだ生きてる？"))
            assertFalse(room.leave(MemberId("first")))
        }

    @Test
    fun `closeRoom すると参加者の送信 Channel が閉じられる`() =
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

            room.join(Member(MemberId("first"), "いちばん"), outbound)

            room.submit(MemberId("first"), "閉じて")
            testScheduler.runCurrent()

            assertFalse(outbound.trySend("閉じた後").isSuccess)
        }

    @Test
    fun `closeRoom すると予約中のタイマーごと job が完了する`() =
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
                Member(MemberId("first"), "いちばん"),
                OverflowPolicy.Unbounded.createChannel(),
            )

            room.submit(MemberId("first"), "閉じて")
            testScheduler.runCurrent()

            assertTrue(room.job.isCompleted)
        }

    @Test
    fun `終了時に残っていた入室要求は拒否される`() =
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
                Member(MemberId("first"), "いちばん"),
                OverflowPolicy.Unbounded.createChannel(),
            )

            room.submit(MemberId("first"), "閉じて")
            // UNDISPATCHED queues the join before the actor gets to close
            val pending =
                async(start = CoroutineStart.UNDISPATCHED) {
                    room.join(
                        Member(MemberId("late"), "おそい"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }

            testScheduler.runCurrent()

            assertFalse(pending.await())
        }

    @Test
    fun `ハンドラが例外を投げても他の部屋は動き続ける`() =
        runTest {
            val thrown = mutableListOf<Throwable>()
            val supervisor =
                backgroundScope +
                    SupervisorJob(backgroundScope.coroutineContext[kotlinx.coroutines.Job]) +
                    CoroutineExceptionHandler { _, cause -> thrown += cause }

            val failingHandler =
                TestRoomHandler(
                    capacity = 2,
                    onMessageAction = { _, _ -> error("ハンドラの不具合") },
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
                    Member(MemberId("first"), "いちばん"),
                    OverflowPolicy.Unbounded.createChannel(),
                )
            }

            failingRoom.submit(MemberId("first"), "壊して")
            testScheduler.runCurrent()

            assertTrue(failingRoom.job.isCompleted)
            assertFalse(healthyRoom.job.isCompleted)
            assertTrue(healthyRoom.submit(MemberId("first"), "まだ生きてる"))
            assertEquals(listOf("ハンドラの不具合"), thrown.map { it.message })
        }

    @Test
    fun `起動前に親スコープが cancel された部屋は入室を待たせずに断る`() =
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
                    Member(MemberId("first"), "いちばん"),
                    OverflowPolicy.Unbounded.createChannel(),
                ),
            )
            assertTrue(room.isClosed)
        }
}
