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
 * **実装は部屋ごとに新しいインスタンスであること。** `Matchmaker` の工場（`newRoom`）が同じ
 * インスタンスを返すと 2 つ目の部屋を作る時点で失敗する（[Room] が二重注入を弾く）。
 * ハンドラは結び付いた 1 つの部屋の名簿と送信先を指すので、使い回すと配送先が入れ替わってしまう。
 *
 * すべてのフックは部屋の Actor ループから **直列に** 呼ばれる。ロックを書く必要はない。
 *
 * ## フックはブロックしないこと
 *
 * フックの中でブロッキング処理（`Thread.sleep`、同期 I/O、`runBlocking` など）をすると、
 * まずその部屋の Actor が塞がる。**被害はその部屋では終わらない。**
 * `Matchmaker` は割り当てのたびに既存の部屋へ順に入室を打診し、その返事を `await` して待つ。
 * この待ちにタイムアウトは無いので、塞がった部屋が 1 つあると **割り当てループ全体が止まり、
 * その部屋とは無関係な新規接続まで（新しい部屋が立つはずの接続も含めて）待たされる。**
 * I/O や重い計算はフックの外（別コルーチン）へ出し、結果は `Room.submit` で部屋へ戻すこと。
 *
 * インターフェース + 引数渡しではなく抽象クラスにしたのは、実装側で `context.broadcast(...)` ではなく
 * `broadcast(...)` と書けるようにするため。トレードオフとしてライフサイクルフックが public になる
 * （Kotlin の protected はサブクラス本体からのみ呼べる可視性なので、サブクラスではない [Room] から
 * フックを呼べない）。
 */
public abstract class RoomHandler<D, C, E> {
    // 結び付いた部屋。1 つの RoomHandler は 1 つの部屋にしか結び付かない（[Room] の init が注入する）
    private var attached: RoomContext<D, E>? = null

    private val context: RoomContext<D, E>
        get() =
            checkNotNull(attached) {
                "RoomHandler がまだ部屋に結び付いていません。" +
                    "フックの外から RoomHandler のメソッドを直接呼んでいないか確認してください"
            }

    /**
     * 部屋を作る [Room] が、Actor を起動する前に 1 度だけ呼ぶ。
     *
     * 2 度目の注入は黙って上書きせず失敗させる。上書きを許すと、工場が同じインスタンスを返した場合に
     * 先に作った部屋のフックが後から作った部屋へ broadcast し、例外も警告も出ないまま配送先が入れ替わる。
     */
    internal fun attach(context: RoomContext<D, E>) {
        check(attached == null) {
            "この RoomHandler は既に別の部屋に結び付いています。" +
                "Matchmaker の newRoom は部屋ごとに新しい RoomHandler のインスタンスを返してください"
        }
        attached = context
    }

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
