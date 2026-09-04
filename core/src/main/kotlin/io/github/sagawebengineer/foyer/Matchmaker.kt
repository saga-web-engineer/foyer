package io.github.sagawebengineer.foyer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.launch

/**
 * 新しく作った部屋が最初の入室を拒否したときに投げられる。
 *
 * [RoomHandler.accepts] は空の部屋に対して true を返す契約になっている。
 * これが破られると誰も入れる部屋が作れず、[Matchmaker.assign] が無限に部屋を作り続けてしまうため、
 * 黙って再試行せず契約違反として即座に失敗させる。
 */
public class RoomRejectedFirstMemberException(
    message: String,
) : IllegalStateException(message)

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
 * 部屋一覧という全部屋を跨ぐ状態を持つが、これも 1 つの Actor で、入力は [Channel] 経由で直列に処理する。
 * ロックを書かないという不変条件は [Room] と同じ。
 *
 * スコープを [SupervisorJob] にするのは、1 つの部屋の異常終了が他の部屋を巻き込まないようにするため。
 * 通常の [Job] では例外が親へ伝播し、サーバー上の全部屋が止まる。
 *
 * @param parentScope 親スコープ。これを cancel すると全部屋が畳まれる
 * @param timeSource [RoomContext.now] が返す時刻。テストでは `{ testScheduler.currentTime }` を渡す
 * @param newRoom 新しい部屋の状態機械を作る工場。Matchmaker は「部屋を作る」ことは知っていても、
 *   それがどんな部屋かは知らない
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
        scope.launch {
            for (command in commands) {
                when (command) {
                    is MatchmakerCommand.Assign -> assignGuarded(command)
                    is MatchmakerCommand.Forget -> rooms.remove(command.room)
                }
            }
        }
    }

    /**
     * 1 件の割り当てが失敗してもループを死なせないための囲い。
     *
     * [handleAssign] はアプリのコード（工場の [newRoom] と [RoomHandler.accepts]）を評価するので
     * 例外を投げ得る。ここで受け止めないとループのコルーチンごと異常終了し、誰も閉じない
     * `commands` だけが残って、以後すべての [assign] が `assigned.await()` から戻れなくなる。
     *
     * 握り潰しはしない。原因はこの割り当てを待っている呼び出し元へそのまま渡し、
     * 巻き添えにするのはその 1 件だけに留める（スコープを [SupervisorJob] にしているのと同じ意図）。
     */
    private suspend fun assignGuarded(command: MatchmakerCommand.Assign<D, C, E>) {
        try {
            handleAssign(command)
        } catch (cancellation: CancellationException) {
            // このループ自身が畳まれる合図。待っている相手に伝えたうえで反復を抜ける
            command.assigned.completeExceptionally(cancellation)
            throw cancellation
        } catch (failure: Throwable) {
            // 既に決着済みなら completeExceptionally は何もしないので、二重完了にはならない
            command.assigned.completeExceptionally(failure)
        }
    }

    /**
     * 参加者を部屋に割り当てる。空いている部屋がなければ新しく作る。
     *
     * 工場（`newRoom`）や [RoomHandler.accepts] が投げた例外は握り潰さず、この呼び出し元へ
     * そのまま伝播する。失敗するのはその 1 件だけで、Matchmaker も他の部屋も生き残る。
     *
     * @throws RoomRejectedFirstMemberException 新しく作った部屋が最初の入室を拒否した場合
     */
    public suspend fun assign(
        member: Member<D>,
        outbound: SendChannel<E>,
    ): Room<D, C, E> {
        val assigned = CompletableDeferred<Room<D, C, E>>()
        commands.send(MatchmakerCommand.Assign(member, outbound, assigned))
        return assigned.await()
    }

    private suspend fun handleAssign(command: MatchmakerCommand.Assign<D, C, E>) {
        for (room in rooms.toList()) {
            val accepted = CompletableDeferred<Boolean>()
            // 部屋がすでに閉じていれば offerJoin が false を返すので、await で止まることはない
            if (room.offerJoin(command.member, command.outbound, accepted) && accepted.await()) {
                command.assigned.complete(room)
                return
            }
        }

        val room = Room(scope, newRoom(), timeSource)
        // 共有可変フラグ（@Volatile var isClosed）を別 Actor から読むのではなく、
        // 部屋の終了を自分のコマンドとして受け取る。rooms に入る前の部屋に対しても
        // Forget は「無ければ何もしない」削除なので無害。ここで先に登録しておけば、
        // 拒否されて後段で job を cancel した場合も含めて取りこぼしなく後始末できる
        room.job.invokeOnCompletion { commands.trySend(MatchmakerCommand.Forget(room)) }

        val accepted = CompletableDeferred<Boolean>()
        room.offerJoin(command.member, command.outbound, accepted)
        if (accepted.await()) {
            // 最初の入室が確定してから rooms に加える。拒否されるかもしれない部屋を
            // 先に加えてしまうと、拒否されたときに割り当て候補として残り続け、
            // 誰にも掃除されない部屋として溜まっていく
            rooms += room
            command.assigned.complete(room)
        } else {
            // 空の部屋を拒否するのは RoomHandler.accepts() の契約違反だが、
            // 起きてしまった以上この部屋はもう誰にも使われない。放置すると Actor が
            // commands を待ち続けたままになる（job が完了せず Forget も飛ばない）ので、
            // ここで job を cancel し、runActor の finally に後始末
            // （保留中の Join の破棄・送信先のクローズ・スコープの解放）をさせる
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
