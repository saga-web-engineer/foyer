package io.github.sagawebengineer.foyer.ktor

import io.github.sagawebengineer.foyer.DEFAULT_OUTBOUND_BUFFER_SIZE
import io.github.sagawebengineer.foyer.Matchmaker
import io.github.sagawebengineer.foyer.Member
import io.github.sagawebengineer.foyer.MemberId
import io.github.sagawebengineer.foyer.OverflowPolicy
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.WebsocketConverterNotFoundException
import io.ktor.server.application.ApplicationCall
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

/** `Route.intercept` is deprecated in Ktor 3.5, so reach `Pipeline.intercept` through a [Hook]. */
private object IdentifyHook : Hook<suspend PipelineContext<Unit, PipelineCall>.() -> Unit> {
    override fun install(
        pipeline: ApplicationCallPipeline,
        handler: suspend PipelineContext<Unit, PipelineCall>.() -> Unit,
    ) {
        pipeline.intercept(ApplicationCallPipeline.Plugins) { handler() }
    }
}

/**
 * Serves WebSocket connections at [path], joining each one to a room from [matchmaker].
 *
 * Requires `install(WebSockets) { contentConverter = ... }`; foyer does not serialize.
 * A `null` from [identify] is rejected with HTTP 400 before the upgrade.
 */
public inline fun <D, reified C : Any, reified E : Any> Route.webSocketRooms(
    path: String,
    matchmaker: Matchmaker<D, C, E>,
    overflow: OverflowPolicy = OverflowPolicy.Disconnect,
    outboundBufferSize: Int = DEFAULT_OUTBOUND_BUFFER_SIZE,
    noinline identify: suspend (ApplicationCall) -> D?,
) {
    webSocketRooms(
        path = path,
        matchmaker = matchmaker,
        clientType = typeInfo<C>(),
        eventType = typeInfo<E>(),
        overflow = overflow,
        outboundBufferSize = outboundBufferSize,
        identify = identify,
    )
}

@PublishedApi
internal fun <D, C : Any, E : Any> Route.webSocketRooms(
    path: String,
    matchmaker: Matchmaker<D, C, E>,
    clientType: TypeInfo,
    eventType: TypeInfo,
    overflow: OverflowPolicy,
    outboundBufferSize: Int,
    identify: suspend (ApplicationCall) -> D?,
) {
    val memberDataKey = AttributeKey<Any>("foyer.member-data.$path")

    route(path) {
        install(
            createRouteScopedPlugin("FoyerIdentify") {
                on(IdentifyHook) {
                    val data = identify(call)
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
                close(
                    CloseReason(
                        CloseReason.Codes.INTERNAL_ERROR,
                        "webSocketRooms: install(WebSockets) { contentConverter = ... } " +
                            "is not configured.",
                    ),
                )
                return@webSocket
            }

            @Suppress("UNCHECKED_CAST")
            val data = call.attributes[memberDataKey] as D
            val member = Member(MemberId(UUID.randomUUID().toString()), data)
            val outbound = overflow.createChannel<E>(outboundBufferSize)

            val sender =
                launch {
                    for (event in outbound) {
                        sendSerialized(event, eventType)
                    }
                    close(CloseReason(CloseReason.Codes.NORMAL, "room closed"))
                }

            try {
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
                                throw cause
                            } catch (_: Exception) {
                                continue
                            }
                        room.submit(member.id, message)
                    }
                } finally {
                    room.leave(member.id)
                }
            } finally {
                outbound.close()
                sender.cancel()
            }
        }
    }
}
