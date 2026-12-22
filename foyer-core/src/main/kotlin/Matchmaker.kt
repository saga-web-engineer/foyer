package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** A newly created room refused its first member. */
public class RoomRejectedFirstMemberException(
    message: String,
) : IllegalStateException(message)

/** The command loop has stopped. It never recovers; existing rooms run on, unreachable. */
public class MatchmakerStoppedException(
    message: String,
    cause: Throwable?,
) : IllegalStateException(message, cause)

/**
 * A hook cancelled the assignment, wrapped so callers do not read it as their own cancellation.
 *
 * The original throwable is somewhere down the `cause` chain, not necessarily the direct `cause`.
 */
public class AssignmentCancelledException(
    message: String,
    cause: Throwable,
) : IllegalStateException(message, cause)

internal sealed interface MatchmakerCommand<D, C, E> {
    data class Assign<D, C, E>(
        val member: Member<D>,
        val outbound: SendChannel<E>,
        val assigned: CompletableDeferred<Room<D, C, E>>,
    ) : MatchmakerCommand<D, C, E>

    data class Forget<D, C, E>(
        val room: Room<D, C, E>,
    ) : MatchmakerCommand<D, C, E>
}

/**
 * Assigns members to rooms, creating one when none will take them.
 *
 * @param parentScope cancelling it stops every room
 * @param timeSource what [RoomContext.now] returns; pass `{ testScheduler.currentTime }` in tests
 * @param closeWhenEmpty close each room once its last member leaves
 * @param newRoom must return a fresh [RoomHandler] on every call
 */
public class Matchmaker<D, C, E>(
    parentScope: CoroutineScope,
    private val timeSource: () -> Long = System::currentTimeMillis,
    private val closeWhenEmpty: Boolean = true,
    private val newRoom: () -> RoomHandler<D, C, E>,
) {
    private val scope =
        CoroutineScope(
            parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]),
        )
    private val commands = Channel<MatchmakerCommand<D, C, E>>(Channel.UNLIMITED)
    private val rooms = mutableListOf<Room<D, C, E>>()

    init {
        val actor =
            scope.launch {
                for (command in commands) {
                    when (command) {
                        is MatchmakerCommand.Assign -> assignGuarded(command)
                        is MatchmakerCommand.Forget -> rooms.remove(command.room)
                    }
                }
            }
        // a finally block is skipped when the job is cancelled before it starts
        actor.invokeOnCompletion { cause -> settleAbandonedCommands(cause) }
    }

    private fun settleAbandonedCommands(cause: Throwable?) {
        commands.close()
        while (true) {
            val pending = commands.tryReceive().getOrNull() ?: break
            if (pending is MatchmakerCommand.Assign) {
                pending.assigned.completeExceptionally(stoppedException(cause))
            }
        }
    }

    private suspend fun assignGuarded(command: MatchmakerCommand.Assign<D, C, E>) {
        try {
            handleAssign(command)
        } catch (failure: Throwable) {
            try {
                // hooks throw CancellationException too, so the type alone proves nothing
                currentCoroutineContext().ensureActive()
            } catch (cancellation: CancellationException) {
                val stopped = stoppedException(cancellation)
                if (failure !== cancellation) stopped.addSuppressed(failure)
                command.assigned.completeExceptionally(stopped)
                throw cancellation
            }

            command.assigned.completeExceptionally(callerFacing(failure))
            if (failure is Error) throw failure
        }
    }

    private fun callerFacing(failure: Throwable): Throwable =
        if (failure is CancellationException) {
            AssignmentCancelledException(
                "The assignment was interrupted by a CancellationException. " +
                    "It is wrapped so you do not read it as your own cancellation.",
                failure,
            )
        } else {
            failure
        }

    private fun stoppedException(cause: Throwable?): MatchmakerStoppedException =
        MatchmakerStoppedException(
            "The Matchmaker command loop has stopped and cannot assign anyone.",
            cause,
        )

    /**
     * Assigns [member] to a room, creating one when none will take them.
     *
     * [RoomHandler.onJoin] runs after the join is settled, so its exceptions do not reach here:
     * `assign` returns a room that has already stopped.
     *
     * @throws RoomRejectedFirstMemberException a new room refused its first member
     * @throws AssignmentCancelledException `newRoom` or [RoomHandler.accepts] threw
     *   [CancellationException]
     * @throws MatchmakerStoppedException the command loop has already stopped
     * @throws IllegalStateException `newRoom` returned a [RoomHandler] bound to another room
     */
    public suspend fun assign(
        member: Member<D>,
        outbound: SendChannel<E>,
    ): Room<D, C, E> {
        val assigned = CompletableDeferred<Room<D, C, E>>()
        try {
            commands.send(MatchmakerCommand.Assign(member, outbound, assigned))
        } catch (closed: ClosedSendChannelException) {
            throw stoppedException(closed)
        }
        return assigned.await()
    }

    private suspend fun handleAssign(command: MatchmakerCommand.Assign<D, C, E>) {
        for (room in rooms.toList()) {
            if (room.join(command.member, command.outbound)) {
                command.assigned.complete(room)
                return
            }
        }

        val room = Room(scope, newRoom(), timeSource, closeWhenEmpty)
        room.job.invokeOnCompletion { commands.trySend(MatchmakerCommand.Forget(room)) }

        if (room.join(command.member, command.outbound)) {
            rooms += room
            command.assigned.complete(room)
        } else {
            room.job.cancel()
            command.assigned.completeExceptionally(
                RoomRejectedFirstMemberException(
                    "A newly created room refused its first member. " +
                        "RoomHandler.accepts() must return true for an empty room.",
                ),
            )
        }
    }
}
