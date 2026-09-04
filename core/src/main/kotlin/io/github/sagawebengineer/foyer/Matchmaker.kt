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

/** 新しく作った部屋が最初の入室を拒否したときに投げられる。 */
public class RoomRejectedFirstMemberException(
    message: String,
) : IllegalStateException(message)

/**
 * コマンド処理ループが終了していて割り当てを処理できないときに投げられる。
 *
 * この [Matchmaker] は回復しない。既に動いている部屋は動き続けるが、到達できなくなる。
 */
public class MatchmakerStoppedException(
    message: String,
    cause: Throwable?,
) : IllegalStateException(message, cause)

/**
 * フックが投げた [CancellationException] で割り当てが中断されたときに投げられる。
 *
 * そのまま返すと呼び出し元が自分のキャンセルと取り違えるため包み替える。
 * 元の例外は `cause` をたどった先にある（直接の `cause` とは限らない）。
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
 * 部屋への自動割り当て。
 *
 * 部屋一覧を持つが、[Room] と同じく入力を [Channel] 経由で直列に処理するのでロックは要らない。
 *
 * @param parentScope 親スコープ。cancel すると全部屋が終了する
 * @param timeSource [RoomContext.now] が返す時刻。テストでは `{ testScheduler.currentTime }` を渡す
 * @param newRoom 部屋の状態機械を作る。**呼ばれるたびに新しい [RoomHandler] を返すこと。**
 *   使い回すと 2 つ目の部屋を作る時点で失敗する
 */
public class Matchmaker<D, C, E>(
    parentScope: CoroutineScope,
    private val timeSource: () -> Long = System::currentTimeMillis,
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
        // finally だと起動前に cancel されたとき通らない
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
                // フックも CancellationException を投げるので型では判別できない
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
                "割り当ての処理が CancellationException で中断されました。" +
                    "呼び出し元自身のキャンセルと取り違えないよう包み替えています",
                failure,
            )
        } else {
            failure
        }

    private fun stoppedException(cause: Throwable?): MatchmakerStoppedException =
        MatchmakerStoppedException(
            "Matchmaker のコマンド処理ループが終了しているため、割り当てを処理できません",
            cause,
        )

    /**
     * 参加者を部屋に割り当てる。空いている部屋がなければ新しく作る。
     *
     * `newRoom` と [RoomHandler.accepts] が投げた例外はそのまま呼び出し元へ伝わり、失敗するのは
     * この 1 件だけ。ただし既存の部屋の [RoomHandler.accepts] が投げた場合、その部屋は終了するので
     * 中にいた参加者は切断される。
     *
     * [RoomHandler.onJoin] の例外は入室が確定した後なのでここには届かず、`assign` は成功して返る。
     * 返るのは終了済みの部屋で、[Room.submit] は false を返す。
     *
     * @throws RoomRejectedFirstMemberException 新しく作った部屋が最初の入室を拒否した場合
     * @throws AssignmentCancelledException `newRoom` や [RoomHandler.accepts] が
     *   [CancellationException] を投げた場合
     * @throws MatchmakerStoppedException 親スコープの cancel などでコマンド処理ループが
     *   既に終了している場合
     * @throws IllegalStateException `newRoom` が、既に別の部屋に結び付いた [RoomHandler] を返した場合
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
            val accepted = CompletableDeferred<Boolean>()
            if (room.offerJoin(command.member, command.outbound, accepted) && accepted.await()) {
                command.assigned.complete(room)
                return
            }
        }

        val room = Room(scope, newRoom(), timeSource)
        room.job.invokeOnCompletion { commands.trySend(MatchmakerCommand.Forget(room)) }

        val accepted = CompletableDeferred<Boolean>()
        room.offerJoin(command.member, command.outbound, accepted)
        if (accepted.await()) {
            rooms += room
            command.assigned.complete(room)
        } else {
            room.job.cancel()
            command.assigned.completeExceptionally(
                RoomRejectedFirstMemberException(
                    "新しく作った部屋が最初の入室を拒否しました。" +
                        "RoomHandler.accepts() は空の部屋に対して true を返す必要があります",
                ),
            )
        }
    }
}
