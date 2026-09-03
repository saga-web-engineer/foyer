package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.SupervisorJob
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

            val accepted = CompletableDeferred<Boolean>()
            room.offerJoin(
                Member(MemberId("first"), "いちばん"),
                OverflowPolicy.Unbounded.createChannel(),
                accepted,
            )
            accepted.await()

            room.submit(MemberId("first"), "閉じて")
            testScheduler.runCurrent()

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

            val accepted = CompletableDeferred<Boolean>()
            room.offerJoin(Member(MemberId("first"), "いちばん"), outbound, accepted)
            accepted.await()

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

            val accepted = CompletableDeferred<Boolean>()
            room.offerJoin(
                Member(MemberId("first"), "いちばん"),
                OverflowPolicy.Unbounded.createChannel(),
                accepted,
            )
            accepted.await()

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

            val firstAccepted = CompletableDeferred<Boolean>()
            room.offerJoin(
                Member(MemberId("first"), "いちばん"),
                OverflowPolicy.Unbounded.createChannel(),
                firstAccepted,
            )
            firstAccepted.await()

            // close と同じバッチで、まだ処理されていない入室要求を積む
            room.submit(MemberId("first"), "閉じて")
            val pendingAccepted = CompletableDeferred<Boolean>()
            room.offerJoin(
                Member(MemberId("late"), "おそい"),
                OverflowPolicy.Unbounded.createChannel(),
                pendingAccepted,
            )

            testScheduler.runCurrent()

            assertFalse(pendingAccepted.await())
        }

    @Test
    fun `ハンドラが例外を投げたら部屋は終了し他の部屋は巻き込まれない`() =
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
                val accepted = CompletableDeferred<Boolean>()
                room.offerJoin(
                    Member(MemberId("first"), "いちばん"),
                    OverflowPolicy.Unbounded.createChannel(),
                    accepted,
                )
                accepted.await()
            }

            failingRoom.submit(MemberId("first"), "壊して")
            testScheduler.runCurrent()

            assertTrue(failingRoom.job.isCompleted)
            assertFalse(healthyRoom.job.isCompleted)
            assertTrue(healthyRoom.submit(MemberId("first"), "まだ生きてる"))
            assertEquals(listOf("ハンドラの不具合"), thrown.map { it.message })
        }
}
