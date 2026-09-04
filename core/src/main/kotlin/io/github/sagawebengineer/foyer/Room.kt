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
 * 1 つの部屋 = 1 つのコルーチン。
 *
 * 名簿・送信先・タイマーはこのクラスが単独で所有し、外部からは [Channel] 経由でしか触れない。
 * コマンドが直列に処理されるので、ロックも `@Volatile` も要らない。
 *
 * 部屋は自分専用の [CoroutineScope] を持つ。親は `Matchmaker` のスコープなので、
 * 上位を cancel すれば全部屋が畳まれ、部屋を閉じればタイマーが子として自動的に止まる。
 */
public class Room<D, C, E> internal constructor(
    parentScope: CoroutineScope,
    private val handler: RoomHandler<D, C, E>,
    private val timeSource: () -> Long,
) {
    init {
        // 何よりも先にハンドラを押さえる。工場が同じ RoomHandler を返した場合はここで失敗するが、
        // スコープも Channel もまだ作られていないので、後始末の要る資源を残さずに構築が中断する
        handler.attach(Context())
    }

    private val scope =
        CoroutineScope(parentScope.coroutineContext + Job(parentScope.coroutineContext[Job]))
    private val commands = Channel<RoomCommand<D, C, E>>(Channel.UNLIMITED)
    private val roster = mutableListOf<Member<D>>()
    private val outbounds = mutableMapOf<MemberId, SendChannel<E>>()
    private var timer: Job? = null
    private var phaseId = 0L
    private var closed = false

    init {
        // context の注入は上の init で済んでいる。Actor はそれより後に起動する。
        // launch はディスパッチされるだけで即座には走らないが、順序を明示しておく
        scope.launch { runActor() }
    }

    /** 部屋のスコープの Job。`Matchmaker` が `invokeOnCompletion` で終了を受け取る。 */
    internal val job: Job
        get() = checkNotNull(scope.coroutineContext[Job])

    /** クライアントからのメッセージを積む。部屋が閉じていれば false。 */
    public fun submit(
        memberId: MemberId,
        message: C,
    ): Boolean = commands.trySend(RoomCommand.Message(memberId, message)).isSuccess

    /** 退室を積む。冪等。部屋が閉じていれば false。 */
    public fun leave(memberId: MemberId): Boolean =
        commands.trySend(RoomCommand.Leave(memberId)).isSuccess

    internal fun offerJoin(
        member: Member<D>,
        outbound: SendChannel<E>,
        accepted: CompletableDeferred<Boolean>,
    ): Boolean = commands.trySend(RoomCommand.Join(member, outbound, accepted)).isSuccess

    private suspend fun runActor() {
        try {
            for (command in commands) {
                try {
                    handle(command)
                } catch (failure: Throwable) {
                    // アプリのフックが投げた場合、このコマンドは既に Channel から取り出されているので
                    // finally の drain では拾えない。飛行中の Join にここで決着をつけてから伝播させる。
                    // 放置すると Matchmaker が accepted.await() から戻れず、以後どの割り当ても進まなくなる。
                    // ただし実際にここで決着がつくのは accepts() が投げた場合だけである。onJoin は
                    // accepted.complete(true) の後に呼ばれるので、この completeExceptionally は no-op に
                    // なる。その場合 assign は成功して返り、返された部屋だけが下の finally で畳まれる
                    if (command is RoomCommand.Join) command.accepted.completeExceptionally(failure)
                    // 握り潰さない。部屋は finally で後始末して畳み、原因は割り当ての呼び出し元と
                    // CoroutineExceptionHandler の両方に届ける
                    throw failure
                }
                // closeRoom() は Channel を閉じるだけなので、閉じる指示が出た時点で既に
                // Channel に積まれていたコマンドまで通常どおり処理されてしまう。
                // 「閉じた後は誰も受け付けない」を守るため、ここで自分から反復を打ち切る
                if (closed) break
            }
        } finally {
            // どんな理由で Actor が終わってもここを通す。ハンドラが例外を投げた場合も含む。
            // 閉じ忘れると Matchmaker が死んだ部屋に割り当てを試み、accepted.await() から戻れなくなる
            commands.close()
            // close() 後は trySend が失敗するので、drain した後に Join は入り込まない
            while (true) {
                val pending = commands.tryReceive().getOrNull() ?: break
                if (pending is RoomCommand.Join) pending.accepted.complete(false)
            }
            // 送信 Channel を閉じることが、ktor 側で WebSocket を閉じる合図になる
            outbounds.values.forEach { it.close() }
            outbounds.clear()
            roster.clear()
            // 予約中のタイマーは子コルーチンなのでここで一緒に止まる。
            // これをしないと job が完了せず、Matchmaker が部屋を掃除できない
            scope.cancel()
        }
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

        // 名簿を先に更新してから onJoin を呼ぶ。ハンドラから見て members に本人が含まれるようにするため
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
        // 名簿にいなければ何もしない。切断検知と ktor 側の finally から二重に届くため冪等にする
        val member = roster.firstOrNull { it.id == command.memberId } ?: return

        roster.remove(member)
        outbounds.remove(member.id)?.close()
        handler.onLeave(member)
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
            // 発火済みで Channel に積まれた Timeout は cancel では取り消せないので、
            // 世代番号を進めて陳腐化させる。この競合はマルチスレッドディスパッチャ上でしか
            // 起こらず単体テストの決定的な実行では再現できないが、「テストが落ちないから」
            // という理由でこのカウンタを削除しないこと
            phaseId += 1
            val scheduledPhaseId = phaseId
            timer =
                scope.launch {
                    delay(duration)
                    // 部屋が閉じた後に発火しても例外にしない。閉じた Channel への trySend は静かに失敗する
                    commands.trySend(RoomCommand.Timeout(scheduledPhaseId))
                }
        }

        override fun cancelTimeout() {
            timer?.cancel()
            // 発火済みで Channel に Timeout が積まれた後だと cancel では取り消せないので、
            // ここでも世代番号を進めて handleTimeout に破棄させる
            phaseId += 1
            timer = null
        }

        override fun closeRoom() {
            // フラグを立てて runActor の反復を打ち切らせたうえで Channel も閉じる。
            // for ループが終わって finally が後始末をする
            closed = true
            commands.close()
        }

        override fun now(): Long = timeSource()
    }

    private fun deliver(
        memberId: MemberId,
        event: E,
    ) {
        val outbound = outbounds[memberId] ?: return
        if (outbound.trySend(event).isSuccess) return

        // 送れない = 相手が閉じたか、OverflowPolicy.Disconnect でバッファが溢れたか。
        // どちらも「この接続はもう使えない」なので同じ扱いにする。
        // ここで名簿を直接触らず自分の Channel に Leave を積むのは、Actor の直列性を守るため。
        // 反復中のリストが壊れるからではない（broadcast は roster.toList() のコピーを反復している）。
        // 理由は再入である。ここから handleLeave を直接呼ぶと、onMessage や onJoin がスタックに
        // 乗ったまま onLeave が走り、「1 コマンド = 1 フック呼び出し」の不変条件と、
        // 積まれたコマンドの処理順が崩れる
        outbound.close()
        commands.trySend(RoomCommand.Leave(memberId))
    }
}
