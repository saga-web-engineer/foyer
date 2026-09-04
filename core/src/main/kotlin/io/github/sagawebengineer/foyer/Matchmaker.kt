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

/**
 * [Matchmaker] のコマンド処理ループが既に終わっているため、割り当てを処理できないときに投げられる。
 *
 * ループが終わる理由は 2 つ。親スコープの cancel と、握り潰さずに再送出する [Error] である。
 * どちらの場合もこの [Matchmaker] はもう回復しないので、再試行しても同じ結果になる。
 *
 * **ただし既存の部屋は道連れにしない。** [Error] でループが死んだ場合、[Matchmaker] のスコープの
 * `SupervisorJob` は生きたままで、そこにぶら下がる部屋も動き続ける（[Room.submit] は true を返し、
 * 参加者どうしの通信も続く）。生きている部屋を巻き添えにしない挙動として妥当だが、その部屋はもう
 * [Matchmaker] から到達できない。部屋一覧を読むループが居らず、部屋が閉じたときの後始末も
 * 誰も処理しないので、回収されるのは親スコープを cancel したときである。
 *
 * [Matchmaker.assign] は任意のコルーチンから呼べるため、ループが死んでも呼び出し元は生きていることが
 * ある。待たせ続ける（＝固める）代わりに、原因の分かる失敗として返すための例外。
 *
 * `cause` に入るものは決着の経路によって違い、**ループを畳んだ原因が必ず入るわけではない。**
 * ループが閉じた `commands` に [Matchmaker.assign] の `send` が弾かれた経路では
 * [ClosedSendChannelException] が入り、ループを畳んだ原因（親スコープの cancel や [Error]）は
 * どこにも入らない。停止時に積まれたまま残っていた割り当てを drain が決着させた経路では、
 * ループの Job の完了原因が入る。
 */
public class MatchmakerStoppedException(
    message: String,
    cause: Throwable?,
) : IllegalStateException(message, cause)

/**
 * 割り当ての処理が [CancellationException] で中断されたときに投げられる。
 *
 * 呼び出し元自身はキャンセルされていないのに [CancellationException] を受け取ると、kotlinx は
 * それを「そのコルーチン自身のキャンセル」として扱い、親にも CoroutineExceptionHandler にも
 * 何も伝えないまま静かに終了させてしまう。他人のキャンセルがそう化けないよう、この型に包み替える。
 *
 * これになるのはアプリのフックが投げた [CancellationException] である。JVM では
 * `kotlin.coroutines.cancellation.CancellationException` が
 * `java.util.concurrent.CancellationException` の typealias なので、フックの中の
 * `withTimeout` が投げる `TimeoutCancellationException`、キャンセル済みの `Future.get()`、
 * `CompletableFuture` 系がすべて該当する。
 *
 * アプリが投げた元の例外は `cause` の連鎖の先に入る。**直接の `cause` とは限らない。**
 * kotlinx の stacktrace recovery（JVM では既定で ON）が `await` で例外のコピーを作り、
 * コピーの `cause` に元の例外を入れるため、連鎖が 1 段深くなる
 * （この例外 → この例外自身のコピー → アプリが投げた [CancellationException]）。
 * 原因を型で探すなら `generateSequence(failure) { it.cause }` のように連鎖を辿ること。
 *
 * [Matchmaker] 自体は生きているので、次の割り当ては通常どおり処理される。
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
 * 部屋一覧という全部屋を跨ぐ状態を持つが、これも 1 つの Actor で、入力は [Channel] 経由で直列に処理する。
 * ロックを書かないという不変条件は [Room] と同じ。
 *
 * スコープを [SupervisorJob] にするのは、1 つの部屋の異常終了が他の部屋を巻き込まないようにするため。
 * 通常の [Job] では例外が親へ伝播し、サーバー上の全部屋が止まる。
 *
 * @param parentScope 親スコープ。これを cancel すると全部屋が畳まれる
 * @param timeSource [RoomContext.now] が返す時刻。テストでは `{ testScheduler.currentTime }` を渡す
 * @param newRoom 新しい部屋の状態機械を作る工場。Matchmaker は「部屋を作る」ことは知っていても、
 *   それがどんな部屋かは知らない。**呼ばれるたびに新しい [RoomHandler] のインスタンスを返すこと。**
 *   ハンドラは 1 つの部屋に結び付くので、同じインスタンスを返すと配送先が入れ替わってしまう。
 *   2 つ目の部屋を作る時点で [IllegalStateException] として弾かれる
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
        // ループがどう終わっても、待たせている割り当てに決着をつけてから終わる。[Room] が
        // `finally` でやっているのと同じことだが、置き場所だけが違う。ループ本体の `finally` では
        // **起動前に cancel された場合に一度も通らない**（launch の本体が実行されないまま
        // Job が完了する）。job の完了フックならその場合も必ず通る
        actor.invokeOnCompletion { cause -> settleAbandonedCommands(cause) }
    }

    /**
     * コマンド処理ループが終わった後に残る（または後から積まれる）[MatchmakerCommand.Assign] を決着させる。
     *
     * `commands` は [Channel.UNLIMITED] なので、閉じない限りループが死んだ後も `send` は成功し続ける。
     * [assign] は任意のコルーチンから呼べる以上、「呼び出し元もこの停止に巻き込まれているはず」は
     * 前提にできない。閉じて drain しないと、呼び出し元が `assigned.await()` から永久に戻れなくなる。
     *
     * ここで触るのは [Channel] と [CompletableDeferred] だけで、Actor が単独で所有する `rooms` には
     * 触らない（どちらもスレッドセーフで、Actor の直列性を壊さない）。
     */
    private fun settleAbandonedCommands(cause: Throwable?) {
        commands.close()
        // close() 後の send は例外になるので、drain した後に Assign は入り込まない
        while (true) {
            val pending = commands.tryReceive().getOrNull() ?: break
            if (pending is MatchmakerCommand.Assign) {
                pending.assigned.completeExceptionally(stoppedException(cause))
            }
        }
    }

    /**
     * 1 件の割り当てが失敗してもループを死なせないための囲い。
     *
     * [handleAssign] はアプリのコード（工場の [newRoom] と [RoomHandler.accepts]）を評価するので
     * 例外を投げ得る。ここで受け止めないとループのコルーチンごと異常終了し、以後の割り当ては
     * すべて [MatchmakerStoppedException] になる（＝失敗した 1 件だけでは済まなくなる）。
     *
     * 握り潰しはしない。原因はこの割り当てを待っている呼び出し元へそのまま渡し、
     * 巻き添えにするのはその 1 件だけに留める（スコープを [SupervisorJob] にしているのと同じ意図）。
     * 例外は 2 つだけ。呼び出し元を静かに殺してしまう [CancellationException] は包み替え、
     * [Error] は [Room] と同じく再送出する。
     */
    private suspend fun assignGuarded(command: MatchmakerCommand.Assign<D, C, E>) {
        try {
            handleAssign(command)
        } catch (failure: Throwable) {
            try {
                // 「このループ自身が畳まれる合図か」を例外の型で判別してはいけない。JVM では
                // kotlin.coroutines.cancellation.CancellationException が
                // java.util.concurrent.CancellationException の typealias なので、アプリのフックの
                // withTimeout や Future.get() が投げたものも同じ型で届く。それを合図と誤読すると、
                // ループはアプリのバグで静かに終わり、以後の割り当てが全部止まる。
                // 型ではなく「実際に自分が畳まれているか」だけを見る
                currentCoroutineContext().ensureActive()
            } catch (cancellation: CancellationException) {
                // 本当に自分が畳まれている。待っている相手に決着をつけてから反復を抜ける。
                // 残りの Assign は settleAbandonedCommands の drain が拾う
                val stopped = stoppedException(cancellation)
                // failure がアプリ由来（例えば accepts() の IllegalArgumentException）で、その直後に
                // cancel が来た順序だと、ここで捨てれば真の原因は completeExceptionally にも
                // CoroutineExceptionHandler にも渡らず消える。suppressed に載せて診断可能性を残す。
                // 畳まれた合図そのものが届いていた場合は cause と重複するだけなので載せない
                if (failure !== cancellation) stopped.addSuppressed(failure)
                command.assigned.completeExceptionally(stopped)
                throw cancellation
            }

            // 自分は生きている。アプリ由来の失敗なので、この 1 件だけ失敗させて次のコマンドへ進む。
            // 既に決着済みなら completeExceptionally は何もしないので、二重完了にはならない
            command.assigned.completeExceptionally(callerFacing(failure))
            // Error（OutOfMemoryError や StackOverflowError）は握らずに再送出する。[Room] と同じ扱い。
            // ループは終わり、以後の割り当ては settleAbandonedCommands が閉じた Channel と
            // その drain が MatchmakerStoppedException として決着させる
            if (failure is Error) throw failure
        }
    }

    /**
     * 呼び出し元に見せてよい形へ整える。
     *
     * [CancellationException] を素通しすると、呼び出し元は自分がキャンセルされていないのに
     * 「自分のキャンセル」として静かに終了してしまう。それ以外はラップせずそのまま渡す。
     */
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
     * 工場（`newRoom`）と [RoomHandler.accepts] が投げた例外は握り潰さず、この呼び出し元へ
     * そのまま伝播する。失敗するのはその 1 件だけで、Matchmaker も他の部屋も生き残る。
     * ただし [CancellationException] だけは [AssignmentCancelledException] に包み替える
     * （素通しすると呼び出し元が何も残さず静かに終了してしまうため）。
     *
     * この 2 つ以外のフックは、ここには届かない。[RoomHandler.onJoin] は入室が確定した後に
     * 呼ばれるので、そこで例外が投げられても `assign` は成功して返る。返ってくるのは
     * **既に畳まれた部屋** で、[Room.submit] は false を返し、送信 Channel は閉じている。
     *
     * 既存の部屋の [RoomHandler.accepts] が投げた場合、その割り当ては他の部屋にも新しい部屋にも
     * フォールバックせず失敗する（アプリのバグを「満室でした」に化けさせないため）。
     * 壊れた部屋はその場で畳まれて一覧から消えるので、犠牲は部屋 1 つにつき割り当て 1 件で自己回復するが、
     * **その部屋にいた既存の参加者は巻き添えで切断される。**
     *
     * @throws RoomRejectedFirstMemberException 新しく作った部屋が最初の入室を拒否した場合
     * @throws AssignmentCancelledException 工場や [RoomHandler.accepts] が
     *   [CancellationException] を投げた場合
     * @throws MatchmakerStoppedException 親スコープの cancel などでコマンド処理ループが
     *   既に終わっている場合。この Matchmaker はもう回復しない
     * @throws IllegalStateException 工場が、既に別の部屋に結び付いた [RoomHandler] を返した場合。
     *   工場は呼ばれるたびに新しいインスタンスを返す必要がある
     */
    public suspend fun assign(
        member: Member<D>,
        outbound: SendChannel<E>,
    ): Room<D, C, E> {
        val assigned = CompletableDeferred<Room<D, C, E>>()
        try {
            commands.send(MatchmakerCommand.Assign(member, outbound, assigned))
        } catch (closed: ClosedSendChannelException) {
            // ループが終わり際に commands を閉じた後。積めなかった以上、誰もこの Assign を
            // 処理しないので、await で固まらせずここで失敗させる
            throw stoppedException(closed)
        }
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
