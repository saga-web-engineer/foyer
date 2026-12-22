# foyer

Room management and matchmaking for Kotlin WebSocket servers.

Each room runs in its own coroutine and handles one thing at a time, so you write no locks.

## Installation

> Not yet published to Maven Central.

```kotlin
dependencies {
    implementation("io.github.saga-web-engineer:foyer-ktor:0.1.0")
}
```

Requires Java 17 or later and Ktor 3.5 or later.

To use foyer without Ktor, depend on `foyer-core` instead.

## Usage

Extend `RoomHandler` to define a room, then serve it with `webSocketRooms`. This is a chat server
with up to four people per room:

```kotlin
import io.github.sagawebengineer.foyer.Matchmaker
import io.github.sagawebengineer.foyer.Member
import io.github.sagawebengineer.foyer.RoomHandler
import io.github.sagawebengineer.foyer.ktor.webSocketRooms
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Say(val text: String)

@Serializable
sealed interface ChatEvent {
    @Serializable
    @SerialName("joined")
    data class Joined(val nickname: String) : ChatEvent

    @Serializable
    @SerialName("said")
    data class Said(val nickname: String, val text: String) : ChatEvent

    @Serializable
    @SerialName("left")
    data class Left(val nickname: String) : ChatEvent
}

class ChatRoom : RoomHandler<String, Say, ChatEvent>() {
    override fun accepts(): Boolean = members.size < 4

    override fun onJoin(member: Member<String>) {
        broadcast(ChatEvent.Joined(member.data))
    }

    override fun onMessage(member: Member<String>, message: Say) {
        broadcast(ChatEvent.Said(member.data, message.text))
    }

    override fun onLeave(member: Member<String>) {
        broadcast(ChatEvent.Left(member.data))
    }

    override fun onTimeout() = Unit
}

fun Application.configureChat() {
    install(WebSockets) {
        contentConverter = KotlinxWebsocketSerializationConverter(Json)
    }

    val matchmaker = Matchmaker<String, Say, ChatEvent>(this) { ChatRoom() }

    routing {
        webSocketRooms("/chat", matchmaker) { call ->
            call.request.queryParameters["nickname"]
        }
    }
}
```

Connecting to `ws://localhost:8080/chat?nickname=alice` joins a room with space, or a new one if
there is none.

The example also needs `ktor-server-websockets`, `ktor-serialization-kotlinx-json` and the Kotlin
serialization plugin. Any Ktor WebSocket `contentConverter` works.

### Type parameters

`RoomHandler<D, C, E>` takes three types:

- `D` — your data about a member. Here, a nickname
- `C` — messages from clients
- `E` — events sent to clients

### Identifying members

The last argument of `webSocketRooms` turns a request into member data. Return `null` to reject the
connection with HTTP 400.

### Inside a room

| Call | Effect |
|---|---|
| `members` | Lists the members in join order |
| `broadcast(event)` | Sends to everyone |
| `broadcast(event) { member -> ... }` | Sends to the members that match |
| `send(memberId, event)` | Sends to one member |
| `scheduleTimeout(duration)` | Calls `onTimeout` later, replacing any pending timeout |
| `cancelTimeout()` | Cancels the pending timeout |
| `closeRoom()` | Closes the room and disconnects everyone |
| `now()` | Returns the current time in epoch milliseconds |

Three rules to follow:

- **Never block in a hook.** One blocked room can hold up every new connection.
- **Call these only from hooks.** From another coroutine, use `Room.submit` instead.
- **`accepts()` must return `true` for an empty room.**

A room closes once its last member leaves. To keep empty rooms open, pass
`closeWhenEmpty = false` to `Matchmaker`.

### Slow clients

Each member has a buffer of 64 outgoing events. `overflow` decides what happens when it fills up:

| Policy | Effect |
|---|---|
| `OverflowPolicy.Disconnect` (default) | Disconnects the member |
| `OverflowPolicy.DropOldest` | Drops the oldest event |
| `OverflowPolicy.Unbounded` | Buffers without limit |

```kotlin
webSocketRooms(
    "/chat",
    matchmaker,
    overflow = OverflowPolicy.DropOldest,
    outboundBufferSize = 16,
) { call -> call.request.queryParameters["nickname"] }
```

### Testing

Pass a time source to control `now()` in tests:

```kotlin
val matchmaker =
    Matchmaker<String, Say, ChatEvent>(
        backgroundScope,
        timeSource = { testScheduler.currentTime },
    ) { ChatRoom() }
```

## License

[Apache License 2.0](LICENSE)
