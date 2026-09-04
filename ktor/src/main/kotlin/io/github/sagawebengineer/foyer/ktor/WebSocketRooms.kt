package io.github.sagawebengineer.foyer.ktor

import io.github.sagawebengineer.foyer.Matchmaker
import io.github.sagawebengineer.foyer.Member
import io.github.sagawebengineer.foyer.MemberId
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.WebsocketConverterNotFoundException
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.Hook
import io.ktor.server.application.PipelineCall
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.websocket.converter
import io.ktor.server.websocket.receiveDeserialized
import io.ktor.server.websocket.sendSerialized
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.util.pipeline.PipelineContext
import io.ktor.util.reflect.TypeInfo
import io.ktor.util.reflect.typeInfo
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * ルートの手前で識別だけを行うフック。
 *
 * `io.ktor.server.routing.intercept`（`Route` の拡張関数）は Ktor 3.5 で非推奨になっており、
 * 将来 Ktor がこれを削除すると `foyer-ktor` がコンパイルできなくなる。代わりに `Pipeline.intercept`
 * という非推奨でない public メンバーを、自前の [Hook] 経由で route scoped plugin から呼び出す。
 * この [PipelineContext] の `finish()` は public（`OnCallContext.finish()` と違い internal ではない）
 * なので、`onCall { ... }` を使うより素直に同じ効果が得られる。
 */
private object IdentifyHook : Hook<suspend PipelineContext<Unit, PipelineCall>.() -> Unit> {
    override fun install(
        pipeline: ApplicationCallPipeline,
        handler: suspend PipelineContext<Unit, PipelineCall>.() -> Unit,
    ) {
        pipeline.intercept(ApplicationCallPipeline.Plugins) { handler() }
    }
}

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
        install(
            createRouteScopedPlugin("FoyerIdentify") {
                on(IdentifyHook) {
                    val data = identifier(call)
                    if (data == null) {
                        call.respond(HttpStatusCode.BadRequest)
                        finish()
                    } else {
                        call.attributes.put(memberDataKey, data as Any)
                    }
                }
            },
        )

        webSocket {
            if (converter == null) {
                // contentConverter が設定されていないと receiveDeserialized は毎回フレームを読まずに
                // 即座に例外を投げる。ここで検知せず catch (_: Exception) { continue } に任せると、
                // 一度も suspend しないまま catch → continue を繰り返す CPU busy loop になる。
                // ここで先に検知し、原因の分かるメッセージで接続を閉じて busy loop を未然に防ぐ
                close(
                    CloseReason(
                        CloseReason.Codes.INTERNAL_ERROR,
                        "webSocketRooms: install(WebSockets) { contentConverter = ... } が" +
                            "設定されていません",
                    ),
                )
                return@webSocket
            }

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

            try {
                // matchmaker.assign は RoomRejectedFirstMemberException / AssignmentCancelledException /
                // MatchmakerStoppedException を投げうる。
                // try の外に置くと、その例外パスだけ外側の finally（outbound.close() /
                // sender.cancel()）を素通りしてしまい、後始末が ktor のセッション破棄に暗黙に
                // 依存する（テストされていない前提になる）。ここに入れて後始末を確実にする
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
                            } catch (cause: WebsocketConverterNotFoundException) {
                                // フレームに依存しない設定エラー。上の converter == null の
                                // チェックで通常は事前に弾かれるが、二重の安全網として再送出する。
                                // フレームの中身の問題ではないので continue して回し続けてはいけない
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
                }
            } finally {
                outbound.close()
                sender.cancel()
            }
        }
    }
}
