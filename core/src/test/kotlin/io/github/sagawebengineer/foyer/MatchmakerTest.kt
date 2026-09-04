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
    fun `新しい部屋が最初の入室を拒否したら部屋の Job が残らない`() =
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
            // job.cancel() は要求するだけなので、実際に部屋の Actor が後始末を終えて
            // Job が完了するところまでスケジューラを進める
            testScheduler.runCurrent()

            // backgroundScope の直接の子は Matchmaker 自身の SupervisorJob だけのはず
            val matchmakerJob =
                backgroundScope.coroutineContext.job.children
                    .single()
            // その子は Matchmaker のコマンド処理ループだけが残るべきで、
            // 拒否された部屋の Job が居座っていないことを確認する
            assertEquals(1, matchmakerJob.children.toList().size)
        }

    @Test
    fun `accepts が例外を投げても割り当ての呼び出し元は固まらず失敗する`() =
        runTest {
            val thrown = mutableListOf<Throwable>()
            // 部屋の異常終了は CoroutineExceptionHandler に届く。捕まえておかないと
            // runTest 自身が未処理例外として拾ってしまい、何を検証したのか分からなくなる
            val supervisedScope =
                backgroundScope + CoroutineExceptionHandler { _, cause -> thrown += cause }
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = supervisedScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    // RoomRejectedFirstMemberException は IllegalStateException なので、
                    // 取り違えないように別系統の例外を投げさせる
                    TestRoomHandler(
                        capacity = 5,
                        acceptsAction = { throw IllegalArgumentException("accepts の不具合") },
                    )
                }

            val failure =
                assertFailsWith<IllegalArgumentException> {
                    // 飛行中の Join を決着させないと、ここは永久に戻らない。
                    // 固まったまま止まらないよう仮想時間のタイムアウトで見張る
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
    fun `工場が例外を投げても Matchmaker は生き残り次の割り当ては成功する`() =
        runTest {
            var creationCount = 0
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    creationCount += 1
                    if (creationCount == 1) throw IllegalArgumentException("工場の不具合")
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
            assertEquals("工場の不具合", failure.message)

            // コマンド処理ループが生きていれば、2 人目以降は通常どおり割り当てられる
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
    fun `工場が同じ RoomHandler を返すと 2 つ目の部屋を作る割り当てが失敗する`() =
        runTest {
            val firstOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            val secondOutbound = OverflowPolicy.Unbounded.createChannel<String>()
            // 利用者がやりがちな誤り。ハンドラは 1 つの部屋に結び付くので、使い回すと
            // 先に作った部屋のフックが後から作った部屋へ broadcast してしまう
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

            // 定員 1 なので 2 人目は新しい部屋を立てに行き、そこで二重注入が弾かれる
            val failure =
                assertFailsWith<IllegalStateException> {
                    withTimeout(5.seconds) {
                        matchmaker.assign(Member(MemberId("second"), "にばん"), secondOutbound)
                    }
                }
            assertEquals(
                "この RoomHandler は既に別の部屋に結び付いています。" +
                    "Matchmaker の newRoom は部屋ごとに新しい RoomHandler のインスタンスを返してください",
                failure.message,
            )

            // 1 つ目の部屋は巻き添えにならず、配送先も奪われていない
            assertTrue(firstRoom.submit(MemberId("first"), "こんにちは"))
            testScheduler.runCurrent()
            assertEquals("こんにちは", firstOutbound.receive())
            assertTrue(secondOutbound.tryReceive().isFailure)
        }

    @Test
    fun `アプリのフックが CancellationException を投げても Matchmaker は生き残り次の割り当ては成功する`() =
        runTest {
            var creationCount = 0
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = backgroundScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    creationCount += 1
                    if (creationCount == 1) {
                        // フックの中の withTimeout やキャンセル済みの Future.get() が投げるものと
                        // まったく同じ型。ループが畳まれる合図と取り違えてはいけない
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
            // kotlinx は await のときに例外のコピーを作るので、アプリが投げた元の
            // CancellationException は cause の連鎖の先に入る
            val originalCancellation =
                generateSequence<Throwable>(failure) { it.cause }
                    .first { it is CancellationException }
            assertEquals("フックのタイムアウト", originalCancellation.message)

            // コマンド処理ループが生きていれば、2 人目以降は通常どおり割り当てられる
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
    fun `割り当てが CancellationException で失敗しても呼び出し元は静かには終わらない`() =
        runTest {
            val observedFailures = mutableListOf<Throwable>()
            // assign を呼ぶ側のスコープ。CancellationException を素通しで受け取ると、この
            // コルーチンは「自分がキャンセルされた」ものとして扱われ、親にも
            // CoroutineExceptionHandler にも何も残さず終わってしまう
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
    fun `親スコープを cancel した後の割り当ては固まらず失敗する`() =
        runTest {
            // Matchmaker を呼び出し元とは別のスコープに置く。ktor でいえば Application の
            // スコープに Matchmaker を作り、リクエストのコルーチンから assign を呼ぶ形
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
                    // ループが commands を閉じていなければ、send は成功して await から戻れない
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("second"), "にばん"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }

            assertTrue(failure.message!!.contains("割り当てを処理できません"))
        }

    @Test
    fun `処理される前に親スコープが cancel された割り当ても決着する`() =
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

            // Channel に積めた場合は finally の drain が、閉じた後なら send が決着させる。
            // どちらの順序でも呼び出し元は同じ失敗を受け取る
            assertIs<MatchmakerStoppedException>(caught)
        }

    @Test
    fun `割り当ての処理中に親スコープが cancel されても積まれていた割り当ては決着する`() =
        runTest {
            val matchmakerScope = CoroutineScope(backgroundScope.coroutineContext + Job())
            val matchmaker =
                Matchmaker<String, String, String>(
                    parentScope = matchmakerScope,
                    timeSource = { testScheduler.currentTime },
                ) {
                    // 工場を踏んだ時点でループは 1 件目の handleAssign の中におり、2 件目以降は
                    // まだ commands に積まれたままである。ここで cancel すれば「積まれたコマンドを
                    // 抱えたままループが死ぬ」順序が決定的に作れる。1 件目は assignGuarded の
                    // ensureActive の分岐が決着させ、2 件目以降は settleAbandonedCommands の
                    // drain だけが決着させられる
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

            // drain が無ければ 2 件目以降は assigned.await() から戻れず、ここが未完了のまま残る
            assertEquals(5, callers.count { it.isCompleted })
            assertEquals(
                listOf("member-1", "member-2", "member-3", "member-4", "member-5"),
                failuresByMember.keys.sorted(),
            )
            failuresByMember.values.forEach { assertIs<MatchmakerStoppedException>(it) }

            // 2 件目以降は send が成功した後に積まれたものなので、閉じた Channel に送信が弾かれる
            // 経路（連鎖に ClosedSendChannelException が現れる）ではありえない。連鎖の先に入るのは
            // ループを畳んだ cancel である。kotlinx が await で例外のコピーを作るぶん、連鎖は
            // MatchmakerStoppedException（コピー）→ MatchmakerStoppedException → cancel の 3 段になる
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
    fun `onJoin が例外を投げても割り当ては成功し畳まれた部屋が返る`() =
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
                    // onJoin は accepted.complete(true) の後に呼ばれるので、assign は成功して返る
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

            // 返ってきた部屋は既に畳まれている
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
                            // 1 人目の入室は通し、2 人目を迎えるときの accepts で壊す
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
                    // 他の部屋にも新しい部屋にもフォールバックせず、この 1 件は失敗する
                    withTimeout(5.seconds) {
                        matchmaker.assign(
                            Member(MemberId("second"), "にばん"),
                            OverflowPolicy.Unbounded.createChannel(),
                        )
                    }
                }
            assertEquals("accepts の不具合", failure.message)

            // 壊れた部屋は即座に畳まれ、無関係だった 1 人目も巻き添えで切断される
            assertFalse(firstRoom.submit(MemberId("first"), "生きてる？"))
            assertFalse(firstOutbound.trySend("届く？").isSuccess)

            // 犠牲は部屋 1 つにつき割り当て 1 件で、次の割り当ては新しい部屋で通る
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
    fun `Error はループごと畳み以後の割り当ては停止として返る`() =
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
                    if (creationCount == 1) throw StackOverflowError("工場の致命的な失敗")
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

            // Error は Room と同じく握らないのでループは終わる。以後の割り当ては固まらず失敗する
            assertFailsWith<MatchmakerStoppedException> {
                withTimeout(5.seconds) {
                    matchmaker.assign(
                        Member(MemberId("second"), "にばん"),
                        OverflowPolicy.Unbounded.createChannel(),
                    )
                }
            }
            assertEquals(listOf("工場の致命的な失敗"), thrown.map { it.message })
        }
}
