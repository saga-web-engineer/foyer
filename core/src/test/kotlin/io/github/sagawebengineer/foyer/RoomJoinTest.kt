package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoomJoinTest {
    @Test
    fun `accepts が true なら入室が受理され onJoin が呼ばれる`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
            val room =
                Room<String, String, String>(
                    parentScope = backgroundScope,
                    handler = handler,
                    timeSource = { testScheduler.currentTime },
                )

            val accepted = CompletableDeferred<Boolean>()
            room.offerJoin(
                Member(MemberId("first"), "いちばん"),
                OverflowPolicy.Unbounded.createChannel(),
                accepted,
            )

            assertTrue(accepted.await())
            assertEquals(listOf("onJoin:first"), handler.calls)
        }

    @Test
    fun `accepts が false なら入室が拒否され onJoin は呼ばれない`() =
        runTest {
            val handler = TestRoomHandler(capacity = 1)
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

            val secondAccepted = CompletableDeferred<Boolean>()
            room.offerJoin(
                Member(MemberId("second"), "にばん"),
                OverflowPolicy.Unbounded.createChannel(),
                secondAccepted,
            )

            assertFalse(secondAccepted.await())
            assertEquals(listOf("onJoin:first"), handler.calls)
        }

    @Test
    fun `名簿は入室順を保つ`() =
        runTest {
            val handler = TestRoomHandler(capacity = 3)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            for (id in listOf("first", "second", "third")) {
                val accepted = CompletableDeferred<Boolean>()
                room.offerJoin(
                    Member(MemberId(id), id),
                    OverflowPolicy.Unbounded.createChannel(),
                    accepted,
                )
                accepted.await()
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
    fun `onJoin の時点で名簿に本人が入っている`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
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

            assertEquals(listOf(listOf("first")), handler.rosterSnapshots)
        }

    @Test
    fun `onLeave の時点で名簿から本人が抜けている`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            for (id in listOf("first", "second")) {
                val accepted = CompletableDeferred<Boolean>()
                room.offerJoin(
                    Member(MemberId(id), id),
                    OverflowPolicy.Unbounded.createChannel(),
                    accepted,
                )
                accepted.await()
            }
            handler.rosterSnapshots.clear()

            room.leave(MemberId("first"))
            testScheduler.runCurrent()

            assertEquals(listOf("onLeave:first"), handler.calls.takeLast(1))
            assertEquals(listOf(listOf("second")), handler.rosterSnapshots)
        }

    @Test
    fun `同じ参加者の退室を二度送っても onLeave は一度しか呼ばれない`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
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

            room.leave(MemberId("first"))
            room.leave(MemberId("first"))
            testScheduler.runCurrent()

            assertEquals(listOf("onJoin:first", "onLeave:first"), handler.calls)
        }

    @Test
    fun `名簿にいない参加者からのメッセージは onMessage を呼ばない`() =
        runTest {
            val handler = TestRoomHandler(capacity = 2)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            room.submit(MemberId("unknown"), "こんにちは")
            testScheduler.runCurrent()

            assertEquals(emptyList(), handler.calls)
        }

    @Test
    fun `定員を超える同時入室があっても定員は守られる`() =
        runTest {
            val handler = TestRoomHandler(capacity = 5)
            val room =
                Room<String, String, String>(
                    backgroundScope,
                    handler,
                    { testScheduler.currentTime },
                )

            val results =
                (1..100).map { index ->
                    val accepted = CompletableDeferred<Boolean>()
                    room.offerJoin(
                        Member(MemberId("member-$index"), "$index"),
                        OverflowPolicy.Unbounded.createChannel(),
                        accepted,
                    )
                    accepted
                }

            assertEquals(5, results.count { it.await() })
        }
}
