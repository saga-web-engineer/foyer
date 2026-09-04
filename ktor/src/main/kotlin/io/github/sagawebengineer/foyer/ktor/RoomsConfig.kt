package io.github.sagawebengineer.foyer.ktor

import io.github.sagawebengineer.foyer.DEFAULT_OUTBOUND_BUFFER_SIZE
import io.github.sagawebengineer.foyer.OverflowPolicy
import io.ktor.server.application.ApplicationCall

/** [webSocketRooms] の設定。 */
public class RoomsConfig<D> {
    internal var identifier: (suspend (ApplicationCall) -> D?)? = null

    /** 受信の遅い参加者への振る舞い。 */
    public var overflow: OverflowPolicy = OverflowPolicy.Disconnect

    /** 参加者ごとの送信バッファのサイズ。[OverflowPolicy.Unbounded] のときは無視される。 */
    public var outboundBufferSize: Int = DEFAULT_OUTBOUND_BUFFER_SIZE

    /**
     * 接続元から参加者データ `D` を作る。
     *
     * `null` を返すと HTTP 400 で拒否し、WebSocket へのアップグレードを行わない。
     */
    public fun identify(block: suspend (ApplicationCall) -> D?) {
        identifier = block
    }
}
