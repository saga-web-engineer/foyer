package io.github.sagawebengineer.foyer

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/** Default size of a member's outbound buffer. */
public const val DEFAULT_OUTBOUND_BUFFER_SIZE: Int = 64

/** What to do with a member that cannot keep up. */
public enum class OverflowPolicy {
    /** Fail the send and drop the member. */
    Disconnect,

    /** Discard the oldest event. For apps that send a full snapshot every time. */
    DropOldest,

    /** Never block, never drop. Memory use is the caller's responsibility. */
    Unbounded,
    ;

    /** Creates the outbound channel for this policy. [bufferSize] is ignored by [Unbounded]. */
    public fun <E> createChannel(bufferSize: Int = DEFAULT_OUTBOUND_BUFFER_SIZE): Channel<E> =
        when (this) {
            Disconnect -> Channel(bufferSize, BufferOverflow.SUSPEND)
            DropOldest -> Channel(bufferSize, BufferOverflow.DROP_OLDEST)
            Unbounded -> Channel(Channel.UNLIMITED)
        }
}
