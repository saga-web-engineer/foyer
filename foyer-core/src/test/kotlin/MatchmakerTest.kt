package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class MatchmakerTest {
    @Test
    fun `空きがある部屋には同じ部屋が割り当てられる`() =
        runTest {
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 2) }

            val firstRoom =
                matchmaker.assign(
                    Member(MemberId("first"), "いちばん"),
                    OverflowPolicy.Unbounded.createChannel(),
                )
            val secondRoom =
                matchmaker.assign(
                    Member(MemberId("second"), "にばん"),
                    OverflowPolicy.Unbounded.createChannel(),
                )

            assertSame(firstRoom, secondRoom)
        }

    @Test
    fun `満室なら新しい部屋が立つ`() =
        runTest {
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 2) }

            val rooms =
                (1..3).map { index ->
                    matchmaker.assign(
                        Member(MemberId("member-$index"), "$index"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }

            assertSame(rooms[0], rooms[1])
            assertNotSame(rooms[1], rooms[2])
        }

    @Test
    fun `閉じた部屋には割り当てられない`() =
        runTest {
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    TestRoomHandler(capacity = 5, onMessageAction = { _, _ -> close() })
                }

            val firstRoom =
                matchmaker.assign(
                    Member(MemberId("first"), "いちばん"),
                    OverflowPolicy.Unbounded.createChannel(),
                )
            firstRoom.submit(MemberId("first"), "閉じて")
            testScheduler.runCurrent()

            val secondRoom =
                matchmaker.assign(
                    Member(MemberId("second"), "にばん"),
                    OverflowPolicy.Unbounded.createChannel(),
                )

            assertNotSame(firstRoom, secondRoom)
        }

    @Test
    fun `100 人を順に割り当てると定員 5 の部屋が 20 個に分かれる`() =
        runTest {
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 5) }

            val rooms =
                (1..100).map { index ->
                    matchmaker.assign(
                        Member(MemberId("member-$index"), "$index"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }

            assertEquals(20, rooms.distinct().size)
        }

    @Test
    fun `新しい部屋が最初の入室を拒否したら例外になる`() =
        runTest {
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 0) }

            val failure =
                assertFailsWith<RoomRejectedFirstMemberException> {
                    matchmaker.assign(
                        Member(MemberId("first"), "いちばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }

            assertTrue(failure.message!!.contains("accepts()"))
        }

    @Test
    fun `最初の入室を拒否された部屋の Job は残らない`() =
        runTest {
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 0) }

            assertFailsWith<RoomRejectedFirstMemberException> {
                matchmaker.assign(
                    Member(MemberId("first"), "いちばん"),
                    OverflowPolicy.Unbounded.createChannel(),
                )
            }
            testScheduler.runCurrent()

            val matchmakerJob =
                backgroundScope.coroutineContext.job.children
                    .single()
            // the refused room's job must not linger
            assertEquals(1, matchmakerJob.children.toList().size)
        }

    @Test
    fun `accepts が例外を投げても割り当ての呼び出し元は待たされない`() =
        runTest {
            val thrown = mutableListOf<Throwable>()
            val supervisedScope =
                backgroundScope + CoroutineExceptionHandler { _, cause -> thrown += cause }
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = supervisedScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    TestRoomHandler(
                        capacity = 5,
                        acceptsAction = { throw IllegalArgumentException("accepts の不具合") },
                    )
                }

            val failure =
                assertFailsWith<IllegalArgumentException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("first"), "いちばん"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }

            assertEquals("accepts の不具合", failure.message)
            assertEquals(listOf("accepts の不具合"), thrown.map { it.message })
        }

    @Test
    fun `newRoom が例外を投げても後続の割り当ては処理される`() =
        runTest {
            var creationCount = 0
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    creationCount += 1
                    if (creationCount == 1) throw IllegalArgumentException("newRoom の不具合")
                    TestRoomHandler(capacity = 5)
                }

            val failure =
                assertFailsWith<IllegalArgumentException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("first"), "いちばん"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }
            assertEquals("newRoom の不具合", failure.message)

            val secondRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("second"), "にばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            val thirdRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("third"), "さんばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }

            assertSame(secondRoom, thirdRoom)
            assertTrue(secondRoom.submit(MemberId("second"), "生きてる"))
        }

    @Test
    fun `newRoom が同じ RoomHandler を返すと 2 つ目の部屋は作れない`() =
        runTest {
            val firstOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val secondOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val sharedHandler =
                TestRoomHandler(
                    capacity = 1,
                    onMessageAction = { _, message -> broadcastToAll(message) },
                )
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) { sharedHandler }

            val firstRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(Member(MemberId("first"), "いちばん"), firstOutbound)
                }

            val failure =
                assertFailsWith<IllegalStateException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(Member(MemberId("second"), "にばん"), secondOutbound)
                    }
                }
            assertEquals(
                "This RoomHandler is already attached to another room. " +
                    "Matchmaker's newRoom must return a fresh instance for every room.",
                failure.message,
            )

            assertTrue(firstRoom.submit(MemberId("first"), "こんにちは"))
            testScheduler.runCurrent()
            assertEquals("こんにちは", firstOutbound.receive())
            assertTrue(secondOutbound.tryReceive().isFailure)
        }

    @Test
    fun `フックが CancellationException を投げても後続の割り当ては処理される`() =
        runTest {
            var creationCount = 0
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    creationCount += 1
                    if (creationCount == 1) {
                        TestRoomHandler(
                            capacity = 5,
                            acceptsAction = { throw CancellationException("フックのタイムアウト") },
                        )
                    } else {
                        TestRoomHandler(capacity = 5)
                    }
                }

            val failure =
                assertFailsWith<AssignmentCancelledException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("first"), "いちばん"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }
            // await copies the exception, so the original sits further down the cause chain
            val originalCancellation =
                generateSequence<Throwable>(failure) { it.cause }
                    .first { it is CancellationException }
            assertEquals("フックのタイムアウト", originalCancellation.message)

            val secondRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("second"), "にばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            val thirdRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("third"), "さんばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }

            assertSame(secondRoom, thirdRoom)
            assertTrue(secondRoom.submit(MemberId("second"), "生きてる"))
        }

    @Test
    fun `CancellationException で失敗した呼び出し元は例外を受け取る`() =
        runTest {
            val observedFailures = mutableListOf<Throwable>()
            val callerScope =
                backgroundScope +
                    SupervisorJob(backgroundScope.coroutineContext[Job]) +
                    CoroutineExceptionHandler { _, cause -> observedFailures += cause }
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    TestRoomHandler(
                        capacity = 5,
                        acceptsAction = { throw CancellationException("フックのタイムアウト") },
                    )
                }

            val caller =
                callerScope.launch {
                    matchmaker.assign(
                        Member(MemberId("first"), "いちばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            testScheduler.runCurrent()

            assertTrue(caller.isCompleted)
            assertEquals(1, observedFailures.size)
            assertIs<AssignmentCancelledException>(observedFailures.single())
        }

    @Test
    fun `親スコープを cancel した後の割り当ては待たされずに失敗する`() =
        runTest {
            val matchmakerScope = CoroutineScope(backgroundScope.coroutineContext + Job())
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = matchmakerScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 5) }

            withTimeout(5.seconds) {
                matchmaker.assign(
                    Member(MemberId("first"), "いちばん"),
                    OverflowPolicy.Unbounded.createChannel(),
                )
            }

            matchmakerScope.cancel()
            testScheduler.runCurrent()

            val failure =
                assertFailsWith<MatchmakerStoppedException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("second"), "にばん"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }

            assertTrue(failure.message!!.contains("cannot assign anyone"))
        }

    @Test
    fun `処理される前に親スコープが cancel されても呼び出し元は失敗を受け取る`() =
        runTest {
            val matchmakerScope = CoroutineScope(backgroundScope.coroutineContext + Job())
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = matchmakerScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 5) }

            matchmakerScope.cancel()
            var caught: Throwable? = null
            backgroundScope.launch {
                try {
                    matchmaker.assign(
                        Member(MemberId("first"), "いちばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                } catch (failure: Throwable) {
                    caught = failure
                }
            }
            testScheduler.runCurrent()

            assertIs<MatchmakerStoppedException>(caught)
        }

    @Test
    fun `処理中に親スコープが cancel されても待機中の割り当ては失敗を受け取る`() =
        runTest {
            val matchmakerScope = CoroutineScope(backgroundScope.coroutineContext + Job())
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = matchmakerScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    // set up the loop to be busy with the first while the rest queue behind it
                    matchmakerScope.cancel()
                    TestRoomHandler(capacity = 5)
                }

            val failuresByMember = mutableMapOf<String, Throwable>()
            val callers =
                (1..5).map { position ->
                    val memberId = MemberId("member-$position")
                    backgroundScope.launch {
                        try {
                            matchmaker.assign(
                                Member(memberId, "$position"),
                                OverflowPolicy.Unbounded.createChannel(),
                            )
                        } catch (failure: Throwable) {
                            failuresByMember[memberId.value] = failure
                        }
                    }
                }
            testScheduler.runCurrent()

            assertEquals(5, callers.count { it.isCompleted })
            assertEquals(
                listOf("member-1", "member-2", "member-3", "member-4", "member-5"),
                failuresByMember.keys.sorted(),
            )
            failuresByMember.values.forEach { assertIs<MatchmakerStoppedException>(it) }

            for (position in 2..5) {
                val deepestCause =
                    generateSequence<Throwable>(failuresByMember.getValue("member-$position")) {
                        it.cause
                    }.last()
                assertIs<CancellationException>(deepestCause)
                assertEquals("Job was cancelled", deepestCause.message)
            }
        }

    @Test
    fun `onJoin が例外を投げても割り当ては成功し終了済みの部屋が返る`() =
        runTest {
            val thrown = mutableListOf<Throwable>()
            val supervisedScope =
                backgroundScope + CoroutineExceptionHandler { _, cause -> thrown += cause }
            val outbound: Channel<String> = OverflowPolicy.Unbounded.createChannel()
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = supervisedScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    TestRoomHandler(
                        capacity = 5,
                        onJoinAction = { throw IllegalArgumentException("onJoin の不具合") },
                    )
                }

            val room =
                withTimeout(5.seconds) {
                    matchmaker.assign(Member(MemberId("first"), "いちばん"), outbound)
                }
            testScheduler.runCurrent()

            assertFalse(room.submit(MemberId("first"), "生きてる？"))
            assertFalse(outbound.trySend("届く？").isSuccess)
            assertEquals(listOf("onJoin の不具合"), thrown.map { it.message })
        }

    @Test
    fun `既存の部屋の accepts が例外を投げると同室の参加者も巻き添えで切断される`() =
        runTest {
            val thrown = mutableListOf<Throwable>()
            val supervisedScope =
                backgroundScope + CoroutineExceptionHandler { _, cause -> thrown += cause }
            var acceptsCount = 0
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = supervisedScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    TestRoomHandler(
                        capacity = 5,
                        acceptsAction = {
                            acceptsCount += 1
                            if (acceptsCount == 2) throw IllegalArgumentException("accepts の不具合")
                        },
                    )
                }
            val firstOutbound: Channel<String> = OverflowPolicy.Unbounded.createChannel()

            val firstRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(Member(MemberId("first"), "いちばん"), firstOutbound)
                }
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("second"), "にばん"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }
            assertEquals("accepts の不具合", failure.message)

            assertFalse(firstRoom.submit(MemberId("first"), "生きてる？"))
            assertFalse(firstOutbound.trySend("届く？").isSuccess)

            val thirdRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("third"), "さんばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            assertNotSame(firstRoom, thirdRoom)
            assertTrue(thirdRoom.submit(MemberId("third"), "生きてる"))
            assertEquals(listOf("accepts の不具合"), thrown.map { it.message })
        }

    @Test
    fun `Error が投げられるとループが終わり以後の割り当ては失敗する`() =
        runTest {
            val thrown = mutableListOf<Throwable>()
            val supervisedScope =
                backgroundScope + CoroutineExceptionHandler { _, cause -> thrown += cause }
            var creationCount = 0
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = supervisedScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    creationCount += 1
                    if (creationCount == 1) throw StackOverflowError("newRoom の致命的な失敗")
                    TestRoomHandler(capacity = 5)
                }

            assertFailsWith<StackOverflowError> {
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("first"), "いちばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            }

            assertFailsWith<MatchmakerStoppedException> {
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("second"), "にばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            }
            assertEquals(listOf("newRoom の致命的な失敗"), thrown.map { it.message })
        }
}
