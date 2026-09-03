package io.github.sagawebengineer.foyer

import kotlin.time.Duration

/**
 * 部屋の Actor がハンドラに渡す操作の集合。
 *
 * ここにある関数はすべて **Actor ループの中からのみ** 呼ばれる前提で書かれており、
 * 内部状態にロックを掛けていない。[RoomHandler] のフックの外から呼んではならない。
 */
public interface RoomContext<D, E> {
    /** 入室順の名簿。呼ぶたびにコピーを返すので、保持しても後から変化しない。 */
    public val members: List<Member<D>>

    /** 名簿の全員にイベントを送る。 */
    public fun broadcast(event: E)

    /**
     * 述語が true を返した参加者にだけイベントを送る。
     *
     * 述語はアプリが書くので、ライブラリは依然として `Member.data` を読まない。
     */
    public fun broadcast(
        event: E,
        to: (Member<D>) -> Boolean,
    )

    /** 特定の参加者にだけイベントを送る。名簿にいなければ何もしない。 */
    public fun send(
        memberId: MemberId,
        event: E,
    )

    /**
     * [duration] 後に [RoomHandler.onTimeout] を呼ぶ。
     *
     * 予約済みのタイマーがあれば破棄して置き換える。部屋あたり同時に 1 本しか持てない。
     */
    public fun scheduleTimeout(duration: Duration)

    /** 予約済みのタイマーを取り消す。すでに発火して届く途中のものも無効化する。 */
    public fun cancelTimeout()

    /** 部屋を閉じる。以後コマンドは受け付けず、タイマーも参加者の送信 Channel も片付けられる。 */
    public fun closeRoom()

    /**
     * 現在時刻（エポックミリ秒）。
     *
     * タイマーと同じ時間源を共有することを保証するために、ライブラリが提供する。
     * 時間源は `Matchmaker` のコンストラクタで差し替えられる。
     */
    public fun now(): Long
}
