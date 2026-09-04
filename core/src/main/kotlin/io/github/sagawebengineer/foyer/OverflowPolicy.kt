package io.github.sagawebengineer.foyer

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/** 送信バッファの既定サイズ。 */
public const val DEFAULT_OUTBOUND_BUFFER_SIZE: Int = 64

/**
 * 受信の遅い参加者（slow consumer）にどう振る舞うか。
 *
 * 既定は [Disconnect]。汎用ライブラリが暗黙にメッセージを捨てるのは危険で、
 * 捨ててよいかはイベントの性質を知るアプリにしか判断できないため。
 */
public enum class OverflowPolicy {
    /** バッファが埋まったら送信に失敗させ、その参加者を切断する。 */
    Disconnect,

    /** バッファが埋まったら古いイベントを捨てる。毎回全量スナップショットを送るアプリ向け。 */
    DropOldest,

    /**
     * バッファを無制限にする。メモリ使用量の責任は利用側が負う。
     *
     * この方針では [createChannel] の `bufferSize`（`foyer-ktor` なら `outboundBufferSize`）は
     * 意味を持たない。指定しても無視される。
     */
    Unbounded,
    ;

    /**
     * この方針に対応する送信 Channel を作る。
     *
     * どの方針でも「`trySend` が失敗した参加者は切断とみなす」という 1 本のルールで扱えるように、
     * 差は Channel の作り方だけに閉じ込めてある。
     * [DropOldest] と [Unbounded] では、閉じている場合を除いて `trySend` は失敗しない。
     *
     * @param bufferSize 送信バッファのサイズ。**[Unbounded] では無視される**
     *   （容量無制限の Channel を作るので、指定しても効果がない）。
     *   [Disconnect] と [DropOldest] でのみ意味を持つ
     */
    public fun <E> createChannel(bufferSize: Int = DEFAULT_OUTBOUND_BUFFER_SIZE): Channel<E> =
        when (this) {
            Disconnect -> Channel(bufferSize, BufferOverflow.SUSPEND)
            DropOldest -> Channel(bufferSize, BufferOverflow.DROP_OLDEST)
            Unbounded -> Channel(Channel.UNLIMITED)
        }
}
