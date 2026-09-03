package io.github.sagawebengineer.foyer

import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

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
}
