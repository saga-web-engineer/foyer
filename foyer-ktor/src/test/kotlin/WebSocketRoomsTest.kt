package io.github.sagawebengineer.foyer.ktor

import io.github.sagawebengineer.foyer.Matchmaker
import io.github.sagawebengineer.foyer.Member
import io.github.sagawebengineer.foyer.RoomHandler
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

private class EchoRoom : RoomHandler<String, String, String>() {
    override fun accepts(): Boolean = members.size < 2

    override fun onJoin(member: Member<String>) {
        broadcast("joined:${member.data}")
    }

    override fun onMessage(
        member: Member<String>,
        message: String,
    ) {
        broadcast("${member.data}:$message")
    }

    override fun onLeave(member: Member<String>) {
        broadcast("left:${member.data}")
    }

    override fun onTimeout() = Unit
}

class WebSocketRoomsTest {
    @Test
    fun `connecting with a nickname tells everyone someone joined`() =
        testApplication {
            application {
                install(WebSockets) { contentConverter = PlainTextConverter() }
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) { call ->
                        call.request.queryParameters["nickname"]
                    }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/game?nickname=alice") {
                assertEquals("joined:alice", (incoming.receive() as Frame.Text).readText())
                close()
            }
        }

    @Test
    fun `a message sent in is delivered to the whole room`() =
        testApplication {
            application {
                install(WebSockets) { contentConverter = PlainTextConverter() }
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) { call ->
                        call.request.queryParameters["nickname"]
                    }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/game?nickname=alice") {
                assertEquals("joined:alice", (incoming.receive() as Frame.Text).readText())
                outgoing.send(Frame.Text("hello"))
                assertEquals("alice:hello", (incoming.receive() as Frame.Text).readText())
                close()
            }
        }

    @Test
    fun `a null from identify answers 400 without upgrading`() =
        testApplication {
            application {
                install(WebSockets) { contentConverter = PlainTextConverter() }
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) { call ->
                        call.request.queryParameters["nickname"]
                    }
                }
            }

            val response = client.get("/game")

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

    @Test
    fun `an undecodable frame is ignored and the connection survives`() =
        testApplication {
            application {
                install(WebSockets) { contentConverter = PlainTextConverter() }
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) { call ->
                        call.request.queryParameters["nickname"]
                    }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/game?nickname=alice") {
                assertEquals("joined:alice", (incoming.receive() as Frame.Text).readText())
                outgoing.send(Frame.Text(""))
                outgoing.send(Frame.Text("still alive"))
                assertEquals("alice:still alive", (incoming.receive() as Frame.Text).readText())
                close()
            }
        }

    @Test
    fun `a missing contentConverter closes the connection promptly instead of busy looping`() =
        testApplication {
            application {
                // deliberately no contentConverter
                install(WebSockets)
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) { call ->
                        call.request.queryParameters["nickname"]
                    }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            withTimeout(5_000) {
                client.webSocket("/game?nickname=alice") {
                    val reason = closeReason.await()
                    assertEquals(CloseReason.Codes.INTERNAL_ERROR.code, reason?.code)
                    assertTrue(reason?.message?.contains("contentConverter") == true)
                }
            }
        }

    @Test
    fun `disconnecting tells the others someone left`() =
        testApplication {
            application {
                install(WebSockets) { contentConverter = PlainTextConverter() }
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) { call ->
                        call.request.queryParameters["nickname"]
                    }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/game?nickname=alice") {
                assertEquals("joined:alice", (incoming.receive() as Frame.Text).readText())

                client.webSocket("/game?nickname=bob") {
                    assertEquals("joined:bob", (incoming.receive() as Frame.Text).readText())
                    close()
                }

                assertEquals("joined:bob", (incoming.receive() as Frame.Text).readText())
                assertEquals("left:bob", (incoming.receive() as Frame.Text).readText())
                close()
            }
        }
}
