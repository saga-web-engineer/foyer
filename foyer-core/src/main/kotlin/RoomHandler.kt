package io.github.sagawebengineer.foyer

import kotlin.time.Duration

/**
 * The room state machine you implement. `D` is member data, `C` client messages, `E` server events.
 *
 * One instance belongs to one room. `Matchmaker`'s `newRoom` must return a fresh one every call.
 *
 * Hooks run serially on the room's actor loop, so no locking is needed. Never block in one:
 * assignment waits on a room without a timeout, so one stuck room stalls every new connection.
 */
public abstract class RoomHandler<D, C, E> {
    private var attached: RoomContext<D, E>? = null

    private val context: RoomContext<D, E>
        get() =
            checkNotNull(attached) {
                "This RoomHandler is not attached to a room yet. " +
                    "Check whether you are calling it from outside a hook."
            }

    internal fun attach(context: RoomContext<D, E>) {
        check(attached == null) {
            "This RoomHandler is already attached to another room. " +
                "Matchmaker's newRoom must return a fresh instance for every room."
        }
        attached = context
    }

    /** Members in join order. */
    protected val members: List<Member<D>>
        get() = context.members

    protected fun broadcast(event: E): Unit = context.broadcast(event)

    protected fun broadcast(
        event: E,
        to: (Member<D>) -> Boolean,
    ): Unit = context.broadcast(event, to)

    protected fun send(
        memberId: MemberId,
        event: E,
    ): Unit = context.send(memberId, event)

    protected fun scheduleTimeout(duration: Duration): Unit = context.scheduleTimeout(duration)

    protected fun cancelTimeout(): Unit = context.cancelTimeout()

    protected fun closeRoom(): Unit = context.closeRoom()

    protected fun now(): Long = context.now()

    /**
     * Whether this room can take one more member right now.
     *
     * Must return true for an empty room, or a new room's first join fails with
     * [RoomRejectedFirstMemberException].
     */
    public abstract fun accepts(): Boolean

    /** Called right after a join is accepted. [members] already contains them. */
    public abstract fun onJoin(member: Member<D>)

    public abstract fun onMessage(
        member: Member<D>,
        message: C,
    )

    /** Called right after a member leaves. [members] no longer contains them. */
    public abstract fun onLeave(member: Member<D>)

    /** Called when a [scheduleTimeout] expires. */
    public abstract fun onTimeout()
}
