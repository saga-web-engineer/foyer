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
        broadcast("入室:${member.data}")
    }

    override fun onMessage(
        member: Member<String>,
        message: String,
    ) {
        broadcast("${member.data}:$message")
    }

    override fun onLeave(member: Member<String>) {
        broadcast("退室:${member.data}")
    }

    override fun onTimeout() = Unit
}

class WebSocketRoomsTest {
    @Test
    fun `ニックネームを付けて接続すると入室が全員に通知される`() =
        testApplication {
            application {
                install(WebSockets) { contentConverter = PlainTextConverter() }
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) {
                        identify { call -> call.request.queryParameters["nickname"] }
                    }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/game?nickname=たろう") {
                assertEquals("入室:たろう", (incoming.receive() as Frame.Text).readText())
                close()
            }
        }

    @Test
    fun `送ったメッセージが部屋の全員に配られる`() =
        testApplication {
            application {
                install(WebSockets) { contentConverter = PlainTextConverter() }
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) {
                        identify { call -> call.request.queryParameters["nickname"] }
                    }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/game?nickname=たろう") {
                assertEquals("入室:たろう", (incoming.receive() as Frame.Text).readText())
                outgoing.send(Frame.Text("こんにちは"))
                assertEquals("たろう:こんにちは", (incoming.receive() as Frame.Text).readText())
                close()
            }
        }

    @Test
    fun `identify が null を返すと 400 でアップグレードされない`() =
        testApplication {
            application {
                install(WebSockets) { contentConverter = PlainTextConverter() }
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) {
                        identify { call -> call.request.queryParameters["nickname"] }
                    }
                }
            }

            val response = client.get("/game")

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

    @Test
    fun `解釈できないフレームは無視して接続を維持する`() =
        testApplication {
            application {
                install(WebSockets) { contentConverter = PlainTextConverter() }
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) {
                        identify { call -> call.request.queryParameters["nickname"] }
                    }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/game?nickname=たろう") {
                assertEquals("入室:たろう", (incoming.receive() as Frame.Text).readText())
                // PlainTextConverter が空文字列を拒否する
                outgoing.send(Frame.Text(""))
                outgoing.send(Frame.Text("まだ生きてる"))
                assertEquals("たろう:まだ生きてる", (incoming.receive() as Frame.Text).readText())
                close()
            }
        }

    @Test
    fun `contentConverter が未設定だと busy loop にならず速やかに接続が閉じる`() =
        testApplication {
            application {
                // わざと contentConverter を設定しない
                install(WebSockets)
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) {
                        identify { call -> call.request.queryParameters["nickname"] }
                    }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            // 修正前は receiveDeserialized が suspend せずに例外を投げ続け、
            // catch (_: Exception) { continue } が無限に回る CPU busy loop になっていた。
            // 5 秒以内に閉じなければここでタイムアウトして落ちる
            withTimeout(5_000) {
                client.webSocket("/game?nickname=たろう") {
                    val reason = closeReason.await()
                    assertEquals(CloseReason.Codes.INTERNAL_ERROR.code, reason?.code)
                    assertTrue(reason?.message?.contains("contentConverter") == true)
                }
            }
        }

    @Test
    fun `切断すると他の参加者に退室が通知される`() =
        testApplication {
            application {
                install(WebSockets) { contentConverter = PlainTextConverter() }
                val matchmaker = Matchmaker<String, String, String>(this) { EchoRoom() }
                routing {
                    webSocketRooms("/game", matchmaker) {
                        identify { call -> call.request.queryParameters["nickname"] }
                    }
                }
            }
            val client = createClient { install(ClientWebSockets) }

            client.webSocket("/game?nickname=たろう") {
                assertEquals("入室:たろう", (incoming.receive() as Frame.Text).readText())

                client.webSocket("/game?nickname=はなこ") {
                    assertEquals("入室:はなこ", (incoming.receive() as Frame.Text).readText())
                    close()
                }

                assertEquals("入室:はなこ", (incoming.receive() as Frame.Text).readText())
                assertEquals("退室:はなこ", (incoming.receive() as Frame.Text).readText())
                close()
            }
        }
}
