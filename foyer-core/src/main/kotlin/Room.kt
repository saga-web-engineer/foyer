package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration

internal sealed interface RoomCommand<D, C, E> {
    data class Join<D, C, E>(
        val member: Member<D>,
        val outbound: SendChannel<E>,
        val accepted: CompletableDeferred<Boolean>,
    ) : RoomCommand<D, C, E>

    data class Message<D, C, E>(
        val memberId: MemberId,
        val message: C,
    ) : RoomCommand<D, C, E>

    data class Leave<D, C, E>(
        val memberId: MemberId,
    ) : RoomCommand<D, C, E>

    data class Timeout<D, C, E>(
        val phaseId: Long,
    ) : RoomCommand<D, C, E>
}

/**
 * One room, one coroutine.
 *
 * Owns the roster, the outbound channels and the timer. Commands are handled serially,
 * so nothing here is locked.
 *
 * @param closeWhenEmpty close the room once its last member leaves
 */
public class Room<D, C, E>(
    parentScope: CoroutineScope,
    private val handler: RoomHandler<D, C, E>,
    private val timeSource: () -> Long = System::currentTimeMillis,
    private val closeWhenEmpty: Boolean = true,
) {
    init {
        // claim the handler before anything else is allocated
        handler.attach(Context())
    }

    private val scope =
        CoroutineScope(parentScope.coroutineContext + Job(parentScope.coroutineContext[Job]))
    private val commands = Channel<RoomCommand<D, C, E>>(Channel.UNLIMITED)
    private val roster = mutableListOf<Member<D>>()
    private val outbounds = mutableMapOf<MemberId, SendChannel<E>>()
    private var timer: Job? = null
    private var phaseId = 0L

    @Volatile
    private var closed = false

    init {
        val actor = scope.launch { runActor() }
        // a finally block is skipped when the job is cancelled before it starts
        actor.invokeOnCompletion { settle() }
    }

    internal val job: Job
        get() = checkNotNull(scope.coroutineContext[Job])

    /** Whether the room has stopped. */
    public val isClosed: Boolean
        get() = closed

    /** Offers a join. False if [RoomHandler.accepts] declined or the room is closed. */
    public suspend fun join(
        member: Member<D>,
        outbound: SendChannel<E>,
    ): Boolean {
        val accepted = CompletableDeferred<Boolean>()
        if (!commands.trySend(RoomCommand.Join(member, outbound, accepted)).isSuccess) return false
        return accepted.await()
    }

    /** Queues a message. False if the room is closed. */
    public fun submit(
        memberId: MemberId,
        message: C,
    ): Boolean = commands.trySend(RoomCommand.Message(memberId, message)).isSuccess

    /** Queues a leave. Idempotent. False if the room is closed. */
    public fun leave(memberId: MemberId): Boolean =
        commands.trySend(RoomCommand.Leave(memberId)).isSuccess

    private suspend fun runActor() {
        for (command in commands) {
            try {
                handle(command)
            } catch (failure: Throwable) {
                if (command is RoomCommand.Join) command.accepted.completeExceptionally(failure)
                throw failure
            }
            if (closed) break
        }
    }

    private fun settle() {
        closed = true
        commands.close()
        while (true) {
            val pending = commands.tryReceive().getOrNull() ?: break
            if (pending is RoomCommand.Join) pending.accepted.complete(false)
        }
        outbounds.values.forEach { it.close() }
        outbounds.clear()
        roster.clear()
        scope.cancel()
    }

    private fun handle(command: RoomCommand<D, C, E>) {
        when (command) {
            is RoomCommand.Join -> handleJoin(command)
            is RoomCommand.Message -> handleMessage(command)
            is RoomCommand.Leave -> handleLeave(command)
            is RoomCommand.Timeout -> handleTimeout(command)
        }
    }

    private fun handleJoin(command: RoomCommand.Join<D, C, E>) {
        if (!handler.accepts()) {
            command.accepted.complete(false)
            return
        }

        roster += command.member
        outbounds[command.member.id] = command.outbound
        command.accepted.complete(true)
        handler.onJoin(command.member)
    }

    private fun handleMessage(command: RoomCommand.Message<D, C, E>) {
        val member = roster.firstOrNull { it.id == command.memberId } ?: return
        handler.onMessage(member, command.message)
    }

    private fun handleLeave(command: RoomCommand.Leave<D, C, E>) {
        val member = roster.firstOrNull { it.id == command.memberId } ?: return

        roster.remove(member)
        outbounds.remove(member.id)?.close()
        handler.onLeave(member)
        if (closeWhenEmpty && roster.isEmpty()) close()
    }

    private fun handleTimeout(command: RoomCommand.Timeout<D, C, E>) {
        if (command.phaseId != phaseId) return
        handler.onTimeout()
    }

    private inner class Context : RoomContext<D, E> {
        override val members: List<Member<D>>
            get() = roster.toList()

        override fun broadcast(event: E): Unit = broadcast(event) { true }

        override fun broadcast(
            event: E,
            to: (Member<D>) -> Boolean,
        ) {
            for (member in roster.toList()) {
                if (to(member)) deliver(member.id, event)
            }
        }

        override fun send(
            memberId: MemberId,
            event: E,
        ): Unit = deliver(memberId, event)

        override fun scheduleTimeout(duration: Duration) {
            timer?.cancel()
            // an already-fired Timeout cannot be cancelled, so discard it by generation
            phaseId += 1
            val scheduledPhaseId = phaseId
            timer =
                scope.launch {
                    delay(duration)
                    commands.trySend(RoomCommand.Timeout(scheduledPhaseId))
                }
        }

        override fun cancelTimeout() {
            timer?.cancel()
            phaseId += 1
            timer = null
        }

        override fun closeRoom(): Unit = close()

        override fun now(): Long = timeSource()
    }

    private fun close() {
        closed = true
        commands.close()
    }

    private fun deliver(
        memberId: MemberId,
        event: E,
    ) {
        val outbound = outbounds[memberId] ?: return
        if (outbound.trySend(event).isSuccess) return

        outbound.close()
        commands.trySend(RoomCommand.Leave(memberId))
    }
}
