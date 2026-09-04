package io.github.sagawebengineer.foyer

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/** 送信バッファの既定サイズ。 */
public const val DEFAULT_OUTBOUND_BUFFER_SIZE: Int = 64

/**
 * 受信の遅い参加者にどう振る舞うか。既定は [Disconnect]。
 *
 * 捨ててよいイベントかどうかはアプリにしか判断できないので、既定では捨てずに切断する。
 */
public enum class OverflowPolicy {
    /** バッファが埋まったら送信に失敗させ、その参加者を切断する。 */
    Disconnect,

    /** バッファが埋まったら古いイベントを捨てる。毎回全量スナップショットを送るアプリ向け。 */
    DropOldest,

    /** バッファを無制限にする。メモリ使用量の責任は利用側が負う。 */
    Unbounded,
    ;

    /**
     * この方針に対応する送信 Channel を作る。
     *
     * @param bufferSize 送信バッファのサイズ。[Unbounded] では無視される
     */
    public fun <E> createChannel(bufferSize: Int = DEFAULT_OUTBOUND_BUFFER_SIZE): Channel<E> =
        when (this) {
            Disconnect -> Channel(bufferSize, BufferOverflow.SUSPEND)
            DropOldest -> Channel(bufferSize, BufferOverflow.DROP_OLDEST)
            Unbounded -> Channel(Channel.UNLIMITED)
        }
}
