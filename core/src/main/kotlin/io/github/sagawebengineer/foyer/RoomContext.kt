package io.github.sagawebengineer.foyer

import kotlin.time.Duration

/**
 * 部屋がハンドラに渡す操作。
 *
 * すべて Actor ループの中から呼ばれる前提で、内部状態にロックを掛けていない。
 * [RoomHandler] のフックの外から呼んではならない。
 */
public interface RoomContext<D, E> {
    /** 入室順の名簿。呼ぶたびにコピーを返す。 */
    public val members: List<Member<D>>

    /** 名簿の全員にイベントを送る。 */
    public fun broadcast(event: E)

    /** [to] が true を返した参加者にだけイベントを送る。 */
    public fun broadcast(
        event: E,
        to: (Member<D>) -> Boolean,
    )

    /** 指定した参加者にだけイベントを送る。名簿にいなければ何もしない。 */
    public fun send(
        memberId: MemberId,
        event: E,
    )

    /**
     * [duration] 後に [RoomHandler.onTimeout] を呼ぶ。
     *
     * 部屋あたり 1 本だけ。予約済みのものがあれば置き換える。
     */
    public fun scheduleTimeout(duration: Duration)

    /** 予約済みのタイマーを取り消す。発火して届く途中のものも無効化する。 */
    public fun cancelTimeout()

    /** 部屋を閉じる。以後コマンドは受け付けず、タイマーと送信 Channel も片付けられる。 */
    public fun closeRoom()

    /** 現在時刻（エポックミリ秒）。タイマーと同じ時間源を返す。 */
    public fun now(): Long
}
