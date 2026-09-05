package io.github.sagawebengineer.foyer

import kotlin.time.Duration

/** Records the hooks it receives, in order. No state machine of its own. */
class TestRoomHandler(
    private val capacity: Int = 2,
    private val acceptsAction: TestRoomHandler.() -> Unit = {},
    private val onJoinAction: TestRoomHandler.(Member<String>) -> Unit = {},
    private val onMessageAction: TestRoomHandler.(Member<String>, String) -> Unit = { _, _ -> },
    private val onLeaveAction: TestRoomHandler.(Member<String>) -> Unit = {},
    private val onTimeoutAction: TestRoomHandler.() -> Unit = {},
) : RoomHandler<String, String, String>() {
    val calls: MutableList<String> = mutableListOf()

    /** The roster as seen from inside each hook. */
    val rosterSnapshots: MutableList<List<String>> = mutableListOf()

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
