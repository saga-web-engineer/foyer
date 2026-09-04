package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.job
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
}
