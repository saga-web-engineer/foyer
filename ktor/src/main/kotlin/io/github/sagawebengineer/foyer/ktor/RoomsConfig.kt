package io.github.sagawebengineer.foyer.ktor

import io.github.sagawebengineer.foyer.DEFAULT_OUTBOUND_BUFFER_SIZE
import io.github.sagawebengineer.foyer.OverflowPolicy
import io.ktor.server.application.ApplicationCall

/** [webSocketRooms] の設定。 */
public class RoomsConfig<D> {
    internal var identifier: (suspend (ApplicationCall) -> D?)? = null

    /** 受信の遅い参加者への振る舞い。 */
    public var overflow: OverflowPolicy = OverflowPolicy.Disconnect

    /**
     * 参加者ごとの送信バッファのサイズ。
     *
     * **[overflow] が [OverflowPolicy.Unbounded] のときは無視される**（バッファが無制限になるため）。
     */
    public var outboundBufferSize: Int = DEFAULT_OUTBOUND_BUFFER_SIZE

    /**
     * 接続元から参加者データ `D` を作る。`null` を返すと HTTP 400 で接続を拒否し、
     * WebSocket へのアップグレードを行わない。
     *
     * [ApplicationCall] をそのまま渡すので、クエリパラメータでもヘッダでも Cookie でも、
     * Ktor の Authentication プラグインの結果からでも識別できる。
     * **ライブラリは認証の仕事に踏み込まない。**
     */
    public fun identify(block: suspend (ApplicationCall) -> D?) {
        identifier = block
    }
}
