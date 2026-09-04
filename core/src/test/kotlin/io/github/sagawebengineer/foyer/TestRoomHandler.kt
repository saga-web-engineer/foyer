package io.github.sagawebengineer.foyer

import kotlin.time.Duration

/** テスト用の記録係。フックが呼ばれた順に文字列を積むだけで、状態機械は持たない。 */
class TestRoomHandler(
    private val capacity: Int = 2,
    private val acceptsAction: TestRoomHandler.() -> Unit = {},
    private val onJoinAction: TestRoomHandler.(Member<String>) -> Unit = {},
    private val onMessageAction: TestRoomHandler.(Member<String>, String) -> Unit = { _, _ -> },
    private val onLeaveAction: TestRoomHandler.(Member<String>) -> Unit = {},
    private val onTimeoutAction: TestRoomHandler.() -> Unit = {},
) : RoomHandler<String, String, String>() {
    val calls: MutableList<String> = mutableListOf()

    /** フックの中から見えた名簿を記録する。名簿更新とフック呼び出しの順序を検証するために使う。 */
    val rosterSnapshots: MutableList<List<String>> = mutableListOf()

    // RoomHandler の protected ヘルパーはサブクラスの本体からしか呼べない。
    // テストのラムダはこのクラスの外に書かれるので、public の窓を開けて渡す
    fun broadcastToAll(event: String): Unit = broadcast(event)

    fun broadcastTo(
        event: String,
        to: (Member<String>) -> Boolean,
    ): Unit = broadcast(event, to)

    fun sendTo(
        memberId: MemberId,
        event: String,
    ): Unit = send(memberId, event)

    fun schedule(duration: Duration): Unit = scheduleTimeout(duration)

    fun cancelSchedule(): Unit = cancelTimeout()

    fun close(): Unit = closeRoom()

    fun currentTime(): Long = now()

    override fun accepts(): Boolean {
        // 例外を投げる差し込み口。定員判定の前に呼び、accepts が失敗するケースを再現する
        acceptsAction()
        return members.size < capacity
    }

    override fun onJoin(member: Member<String>) {
        calls += "onJoin:${member.id.value}"
        rosterSnapshots += members.map { it.id.value }
        onJoinAction(member)
    }

    override fun onMessage(
        member: Member<String>,
        message: String,
    ) {
        calls += "onMessage:${member.id.value}:$message"
        onMessageAction(member, message)
    }

    override fun onLeave(member: Member<String>) {
        calls += "onLeave:${member.id.value}"
        rosterSnapshots += members.map { it.id.value }
        onLeaveAction(member)
    }

    override fun onTimeout() {
        calls += "onTimeout"
        onTimeoutAction()
    }
}
