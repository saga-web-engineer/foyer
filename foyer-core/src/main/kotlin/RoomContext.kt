package io.github.sagawebengineer.foyer

import kotlin.time.Duration

/**
 * What a room lets its handler do.
 *
 * Nothing here is locked. Never call it from outside a [RoomHandler] hook.
 */
public interface RoomContext<D, E> {
    /** Members in join order. Returns a copy on every call. */
    public val members: List<Member<D>>

    /** Sends an event to everyone. */
    public fun broadcast(event: E)

    /** Sends an event to the members [to] returns true for. */
    public fun broadcast(
        event: E,
        to: (Member<D>) -> Boolean,
    )

    /** Sends an event to one member. Does nothing if they are not in the room. */
    public fun send(
        memberId: MemberId,
        event: E,
    )

    /** Calls [RoomHandler.onTimeout] after [duration]. One per room; replaces any pending one. */
    public fun scheduleTimeout(duration: Duration)

    /** Cancels the pending timeout, including one already fired but not yet delivered. */
    public fun cancelTimeout()

    /** Closes the room. Timers and outbound channels are cleaned up. */
    public fun closeRoom()

    /** Epoch milliseconds, from the same time source as the timers. */
    public fun now(): Long
}
