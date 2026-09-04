package io.github.sagawebengineer.foyer

import kotlin.time.Duration

/**
 * アプリが実装する部屋の状態機械。
 *
 * 型引数は 3 つ。
 * - `D` 参加者に紐づくデータ。ライブラリは中身を読まない
 * - `C` クライアントから届くメッセージ
 * - `E` サーバーが送るイベント
 *
 * すべてのフックは部屋の Actor ループから **直列に** 呼ばれる。ロックを書く必要はない。
 * 逆に、フックの中でブロッキング処理をするとその部屋全体が止まる。
 *
 * インターフェース + 引数渡しではなく抽象クラスにしたのは、実装側で `context.broadcast(...)` ではなく
 * `broadcast(...)` と書けるようにするため。トレードオフとしてライフサイクルフックが public になる
 * （Kotlin の protected はサブクラス本体からのみ呼べる可視性なので、サブクラスではない [Room] から
 * フックを呼べない）。
 */
public abstract class RoomHandler<D, C, E> {
    internal lateinit var context: RoomContext<D, E>

    /** 入室順の名簿。 */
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
     * この部屋が今 1 人受け入れられるか。
     *
     * 定員も「待機中しか入れない」もアプリの判断なので、ライブラリは定員という概念を持たない。
     * Actor ループの中で評価されるため、同時入室で定員を超えることはない。
     *
     * **空の部屋に対しては true を返すこと。** 新しく作った部屋が最初の入室を断ると
     * [RoomRejectedFirstMemberException] になる。
     */
    public abstract fun accepts(): Boolean

    /** 入室が受理された直後に呼ばれる。この時点で [members] には本人が含まれている。 */
    public abstract fun onJoin(member: Member<D>)

    public abstract fun onMessage(
        member: Member<D>,
        message: C,
    )

    /** 退室の直後に呼ばれる。この時点で [members] から本人は抜けている。 */
    public abstract fun onLeave(member: Member<D>)

    /** [scheduleTimeout] で予約した時刻に呼ばれる。 */
    public abstract fun onTimeout()
}
