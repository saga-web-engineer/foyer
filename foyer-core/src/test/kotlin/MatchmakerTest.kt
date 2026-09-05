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
    fun `a room with space takes the next member too`() =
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
            val secondRoom =
                matchmaker.assign(
                    Member(MemberId("second"), "second"),
                    OverflowPolicy.Unbounded.createChannel(),
                )

            assertSame(firstRoom, secondRoom)
        }

    @Test
    fun `a full room makes the next member start a new one`() =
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
    fun `a closed room takes nobody`() =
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
                    Member(MemberId("first"), "first"),
                    OverflowPolicy.Unbounded.createChannel(),
                )
            firstRoom.submit(MemberId("first"), "close")
            testScheduler.runCurrent()

            val secondRoom =
                matchmaker.assign(
                    Member(MemberId("second"), "second"),
                    OverflowPolicy.Unbounded.createChannel(),
                )

            assertNotSame(firstRoom, secondRoom)
        }

    @Test
    fun `assigning 100 members fills 20 rooms of 5`() =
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
    fun `a new room refusing its first member raises`() =
        runTest {
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 0) }

            val failure =
                assertFailsWith<RoomRejectedFirstMemberException> {
                    matchmaker.assign(
                        Member(MemberId("first"), "first"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }

            assertTrue(failure.message!!.contains("accepts()"))
        }

    @Test
    fun `the job of a room that refused its first member does not linger`() =
        runTest {
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 0) }

            assertFailsWith<RoomRejectedFirstMemberException> {
                matchmaker.assign(
                    Member(MemberId("first"), "first"),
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
    fun `a throwing accepts does not leave the caller waiting`() =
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
                        acceptsAction = { throw IllegalArgumentException("accepts is broken") },
                    )
                }

            val failure =
                assertFailsWith<IllegalArgumentException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("first"), "first"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }

            assertEquals("accepts is broken", failure.message)
            assertEquals(listOf("accepts is broken"), thrown.map { it.message })
        }

    @Test
    fun `a throwing newRoom does not stop later assignments`() =
        runTest {
            var creationCount = 0
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    creationCount += 1
                    if (creationCount == 1) throw IllegalArgumentException("newRoom is broken")
                    TestRoomHandler(capacity = 5)
                }

            val failure =
                assertFailsWith<IllegalArgumentException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("first"), "first"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }
            assertEquals("newRoom is broken", failure.message)

            val secondRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("second"), "second"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            val thirdRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("third"), "third"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }

            assertSame(secondRoom, thirdRoom)
            assertTrue(secondRoom.submit(MemberId("second"), "still alive"))
        }

    @Test
    fun `reusing a RoomHandler fails when the second room is created`() =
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
                    matchmaker.assign(Member(MemberId("first"), "first"), firstOutbound)
                }

            val failure =
                assertFailsWith<IllegalStateException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(Member(MemberId("second"), "second"), secondOutbound)
                    }
                }
            assertEquals(
                "This RoomHandler is already attached to another room. " +
                    "Matchmaker's newRoom must return a fresh instance for every room.",
                failure.message,
            )

            assertTrue(firstRoom.submit(MemberId("first"), "hello"))
            testScheduler.runCurrent()
            assertEquals("hello", firstOutbound.receive())
            assertTrue(secondOutbound.tryReceive().isFailure)
        }

    @Test
    fun `a hook throwing CancellationException does not stop later assignments`() =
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
                            acceptsAction = { throw CancellationException("the hook timed out") },
                        )
                    } else {
                        TestRoomHandler(capacity = 5)
                    }
                }

            val failure =
                assertFailsWith<AssignmentCancelledException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("first"), "first"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }
            // await copies the exception, so the original sits further down the cause chain
            val originalCancellation =
                generateSequence<Throwable>(failure) { it.cause }
                    .first { it is CancellationException }
            assertEquals("the hook timed out", originalCancellation.message)

            val secondRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("second"), "second"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            val thirdRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("third"), "third"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }

            assertSame(secondRoom, thirdRoom)
            assertTrue(secondRoom.submit(MemberId("second"), "still alive"))
        }

    @Test
    fun `a caller failed by a CancellationException gets an exception back`() =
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
                        acceptsAction = { throw CancellationException("the hook timed out") },
                    )
                }

            val caller =
                callerScope.launch {
                    matchmaker.assign(
                        Member(MemberId("first"), "first"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            testScheduler.runCurrent()

            assertTrue(caller.isCompleted)
            assertEquals(1, observedFailures.size)
            assertIs<AssignmentCancelledException>(observedFailures.single())
        }

    @Test
    fun `assigning after the parent scope is cancelled fails instead of hanging`() =
        runTest {
            val matchmakerScope = CoroutineScope(backgroundScope.coroutineContext + Job())
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = matchmakerScope,
                    timeSource = { testScheduler.currentTime },
                ) { TestRoomHandler(capacity = 5) }

            withTimeout(5.seconds) {
                matchmaker.assign(
                    Member(MemberId("first"), "first"),
                    OverflowPolicy.Unbounded.createChannel(),
                )
            }

            matchmakerScope.cancel()
            testScheduler.runCurrent()

            val failure =
                assertFailsWith<MatchmakerStoppedException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("second"), "second"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }

            assertTrue(failure.message!!.contains("cannot assign anyone"))
        }

    @Test
    fun `a caller gets a failure when the parent scope is cancelled before its turn`() =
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
                        Member(MemberId("first"), "first"),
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
    fun `queued callers get a failure when the parent scope is cancelled mid-assignment`() =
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
    fun `a throwing onJoin still returns a room, one that has already stopped`() =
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
                        onJoinAction = { throw IllegalArgumentException("onJoin is broken") },
                    )
                }

            val room =
                withTimeout(5.seconds) {
                    matchmaker.assign(Member(MemberId("first"), "first"), outbound)
                }
            testScheduler.runCurrent()

            assertFalse(room.submit(MemberId("first"), "still alive?"))
            assertFalse(outbound.trySend("delivered?").isSuccess)
            assertEquals(listOf("onJoin is broken"), thrown.map { it.message })
        }

    @Test
    fun `a throwing accepts on an existing room disconnects the members already in it`() =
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
                            if (acceptsCount == 2) {
                                throw IllegalArgumentException("accepts is broken")
                            }
                        },
                    )
                }
            val firstOutbound: Channel<String> = OverflowPolicy.Unbounded.createChannel()

            val firstRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(Member(MemberId("first"), "first"), firstOutbound)
                }
            val failure =
                assertFailsWith<IllegalArgumentException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("second"), "second"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }
            assertEquals("accepts is broken", failure.message)

            assertFalse(firstRoom.submit(MemberId("first"), "still alive?"))
            assertFalse(firstOutbound.trySend("delivered?").isSuccess)

            val thirdRoom =
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("third"), "third"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            assertNotSame(firstRoom, thirdRoom)
            assertTrue(thirdRoom.submit(MemberId("third"), "still alive"))
            assertEquals(listOf("accepts is broken"), thrown.map { it.message })
        }

    @Test
    fun `an Error ends the loop and every later assignment fails`() =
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
                    if (creationCount == 1) throw StackOverflowError("newRoom failed fatally")
                    TestRoomHandler(capacity = 5)
                }

            assertFailsWith<StackOverflowError> {
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("first"), "first"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            }

            assertFailsWith<MatchmakerStoppedException> {
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("second"), "second"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            }
            assertEquals(listOf("newRoom failed fatally"), thrown.map { it.message })
        }
}
