package io.github.sagawebengineer.foyer.ktor

import io.github.sagawebengineer.foyer.Matchmaker
import io.github.sagawebengineer.foyer.Member
import io.github.sagawebengineer.foyer.MemberId
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.intercept
import io.ktor.server.routing.route
import io.ktor.server.websocket.receiveDeserialized
import io.ktor.server.websocket.sendSerialized
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.util.reflect.TypeInfo
import io.ktor.util.reflect.typeInfo
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * [path] に WebSocket のエンドポイントを生やし、接続を [matchmaker] が割り当てた部屋につなぐ。
 *
 * `install(WebSockets) { contentConverter = ... }` が済んでいることが前提。
 * **ライブラリは直列化を持たない。** 何のフォーマットで話すかは利用側が決める。
 */
public inline fun <D, reified C : Any, reified E : Any> Route.webSocketRooms(
    path: String,
    matchmaker: Matchmaker<D, C, E>,
    configure: RoomsConfig<D>.() -> Unit,
) {
    webSocketRooms(
        path = path,
        matchmaker = matchmaker,
        clientType = typeInfo<C>(),
        eventType = typeInfo<E>(),
        config = RoomsConfig<D>().apply(configure),
    )
}

/**
 * [webSocketRooms] の実体。
 *
 * 型引数の実体化のためだけに公開側を inline にし、本体はここに置く。
 * inline 関数の中に長い本体を書くと、利用側のクラスにすべて展開されてしまうため。
 */
@PublishedApi
internal fun <D, C : Any, E : Any> Route.webSocketRooms(
    path: String,
    matchmaker: Matchmaker<D, C, E>,
    clientType: TypeInfo,
    eventType: TypeInfo,
    config: RoomsConfig<D>,
) {
    val identifier =
        checkNotNull(config.identifier) { "webSocketRooms には identify { ... } の指定が必要です" }
    val memberDataKey = AttributeKey<Any>("foyer.member-data.$path")

    route(path) {
        // webSocket ハンドラより前に走るので、ここで弾けばアップグレードは起きない。
        // 「まだ参加していない接続」という中間状態を作らないための配置
        intercept(ApplicationCallPipeline.Plugins) {
            val data = identifier(call)
            if (data == null) {
                call.respond(HttpStatusCode.BadRequest)
                finish()
            } else {
                call.attributes.put(memberDataKey, data as Any)
            }
        }

        webSocket {
            @Suppress("UNCHECKED_CAST")
            val data = call.attributes[memberDataKey] as D
            val member = Member(MemberId(UUID.randomUUID().toString()), data)
            val outbound = config.overflow.createChannel<E>(config.outboundBufferSize)

            val sender =
                launch {
                    for (event in outbound) {
                        // 相手が遅いとここで詰まり、outbound が溢れて OverflowPolicy が効く
                        sendSerialized(event, eventType)
                    }
                    // 部屋が閉じた、または slow consumer として切り離された
                    close(CloseReason(CloseReason.Codes.NORMAL, "room closed"))
                }

            val room = matchmaker.assign(member, outbound)

            try {
                while (true) {
                    val message =
                        try {
                            receiveDeserialized<C>(clientType)
                        } catch (_: ClosedReceiveChannelException) {
                            break
                        } catch (cause: CancellationException) {
                            throw cause
                        } catch (_: Exception) {
                            // contentConverter は利用側が選ぶので、投げる例外の型をライブラリは知り得ない。
                            // 解釈できないフレームは捨てて接続を維持する
                            continue
                        }
                    room.submit(member.id, message)
                }
            } finally {
                // 部屋側の切断検知からも Leave が届きうるが、Leave は冪等
                room.leave(member.id)
                outbound.close()
                sender.cancel()
            }
        }
    }
}
