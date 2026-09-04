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
 * **1 つのインスタンスは 1 つの部屋にしか結び付かない。** `Matchmaker` の `newRoom` は
 * 呼ばれるたびに新しいインスタンスを返すこと。使い回すと 2 つ目の部屋を作る時点で失敗する。
 *
 * すべてのフックは部屋の Actor ループから **直列に** 呼ばれる。ロックを書く必要はない。
 *
 * ## フックの中でブロックしないこと
 *
 * `Thread.sleep`・同期 I/O・`runBlocking` などでフックが止まると、その部屋だけでは済まない。
 * `Matchmaker` は割り当てのたびに既存の部屋へ入室を打診し、返事をタイムアウトなしで待つ。
 * そのため**割り当て全体が止まり、無関係な新規接続まで待たされる。**
 * 時間のかかる処理は別のコルーチンへ出し、結果は `Room.submit` で部屋へ返すこと。
 */
public abstract class RoomHandler<D, C, E> {
    private var attached: RoomContext<D, E>? = null

    private val context: RoomContext<D, E>
        get() =
            checkNotNull(attached) {
                "RoomHandler がまだ部屋に結び付いていません。" +
                    "フックの外から RoomHandler のメソッドを直接呼んでいないか確認してください"
            }

    /** 部屋を作る [Room] が、Actor を起動する前に 1 度だけ呼ぶ。 */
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
     * ライブラリは定員という概念を持たない。何人までか、待機中だけかはアプリが決める。
     * Actor ループの中で評価されるので、同時入室で判定をすり抜けることはない。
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
