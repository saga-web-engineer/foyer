# foyer

Kotlin の部屋（ルーム）管理ライブラリ。**部屋 = 1 コルーチンの Actor** で、名簿・イベント配送・
タイマー・自動マッチングを持つ。状態は 1 本のコルーチンが単独で所有し、入力は `Channel` 経由で
直列に処理されるため、利用側はロックを書かない。

- `foyer-core` — 依存は kotlinx-coroutines のみ。通信手段を知らない
- `foyer-ktor` — Ktor の WebSocket に繋ぐアダプタ

## インストール

```kotlin
dependencies {
    implementation("io.github.saga-web-engineer:foyer-ktor:0.1.0")
}
```

`foyer-core` は `api` で引き込まれるので明示は不要。Ktor を使わないなら `foyer-core` を単体で使う。

> **0.1.0 は未公開。** リポジトリ上は `0.1.0-SNAPSHOT` で、composite build
> （`includeBuild("../foyer")`）で参照する。**この注記は `VERSION_NAME` を上げるのと同じコミットで消す。**

## 使い方

型引数は 3 つ。`D` は参加者データ、`C` はクライアントからのメッセージ、`E` はサーバーが送るイベント。
ライブラリが読むのは `Member.id` だけで、`D` の中身は参照しない。

```kotlin
@Serializable
data class Say(val text: String)

@Serializable
sealed interface ChatEvent {
    @Serializable
    data class Joined(val nickname: String, val count: Int) : ChatEvent

    @Serializable
    data class Said(val nickname: String, val text: String) : ChatEvent

    @Serializable
    data class Left(val nickname: String) : ChatEvent
}

class ChatRoom : RoomHandler<String, Say, ChatEvent>() {
    override fun accepts(): Boolean = members.size < 4

    override fun onJoin(member: Member<String>) {
        broadcast(ChatEvent.Joined(member.data, members.size))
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
            call.request.queryParameters["nickname"]?.takeIf { it.isNotBlank() }
        }
    }
}
```

`ws://localhost:8080/chat?nickname=たろう` に接続すると、空いている部屋か、なければ新しい部屋へ
自動的に割り当てられる。

### 直列化は利用側が持つ

foyer は直列化を持たないので `contentConverter` は必ず設定する。未設定なら接続時に検知して
`INTERNAL_ERROR` で閉じる。

### `newRoom` は毎回新しいインスタンスを返す

`Matchmaker` の最後の引数（`{ ChatRoom() }`）は部屋を作るたびに呼ばれる。ハンドラは 1 つの部屋に
結び付くので、使い回すと配送先が入れ替わる。2 つ目の部屋を作る時点で `IllegalStateException` になる。

### `accepts()` は空の部屋に true を返す

新しく作った部屋が最初の入室を断ると、誰も入れる部屋が作れないまま部屋が増え続けるため、
`assign` は再試行せず `RoomRejectedFirstMemberException` で失敗する。

### `assign` のそのほかの例外

違いはリトライしてよいか。

- `AssignmentCancelledException` — この 1 件だけの失敗。リトライしてよい
- `MatchmakerStoppedException` — ループが終了している。回復しない。既存の部屋は動き続けるが到達できない

### 識別はアップグレードの前

最後の引数が `null` を返すと **HTTP 400** で拒否し、WebSocket へのアップグレードを行わない。
`ApplicationCall` をそのまま渡すので、クエリでもヘッダでも Cookie でも `Authentication` の結果でもよい。

「接続したがまだ参加していない」という中間状態が無いので、`join` メッセージも
`ALREADY_JOINED` のようなエラーも発生しない。

## スレッドモデル

`RoomHandler` のフックと、そこから呼ぶ `broadcast` / `send` / `scheduleTimeout` / `cancelTimeout` /
`closeRoom` / `now` は、すべて部屋の Actor ループから直列に呼ばれる。ハンドラのフィールドはロックなしの
`var` でよく、同時入室が `accepts()` をすり抜けることもない。

制約が 2 つある。

- **フックの中でブロックしない。** `Matchmaker` は割り当てのたびに既存の部屋へ入室を打診し、返事を
  タイムアウトなしで待つ。塞がった部屋が 1 つあると割り当て全体が止まり、無関係な新規接続まで
  待たされる。時間のかかる処理は別のコルーチンへ出し、結果は `Room.submit` で返す
- **`RoomContext` の操作をフックの外から呼ばない。** ロックを掛けていないので直列性が壊れる

部屋の外から触ってよいのは `Room.join`・`Room.submit`・`Room.leave`・`Room.isClosed` の 4 つだけ。
`submit` と `leave` は `Channel` に積む非 suspend 関数で、部屋が閉じていれば `false` を返す。

部屋が 1 つで足りるなら `Matchmaker` を通さず `Room` を直接作ってよい。

```kotlin
val room = Room<String, Say, ChatEvent>(parentScope = scope, handler = ChatRoom())
room.join(Member(MemberId("m1"), "たろう"), outbound)
```

### 名簿はライブラリが所有する

broadcast の宛先も切断検知も空き判定も名簿を要求するので、構造的にライブラリ側にしか置けない。
結果として、名簿はライブラリ、それ以外の状態はアプリ、と所有者が分かれる。

> **常に `members` を正とし、派生状態は導出または照合すること。**

`onJoin` の時点で `members` に本人が含まれ、`onLeave` の時点では抜けている。`MemberId` をキーにした
`Map` を正として反復すると、消し忘れた参加者が幽霊として出る。`members` は入室順の `List` で、
呼ぶたびにコピーを返す。

## `OverflowPolicy`

参加者ごとの送信バッファが埋まったときの振る舞い。既定は `Disconnect`、バッファは 64。

| 方針 | 振る舞い | 向いている用途 |
|---|---|---|
| `Disconnect`（既定） | 送信に失敗させ、その参加者を切断する | イベントが差分で、1 つ落とすと状態が壊れるアプリ |
| `DropOldest` | 古いイベントを捨てる | 毎回全量スナップショットを送るアプリ |
| `Unbounded` | 無制限に溜める | メモリ使用量の責任を利用側が負えるとき |

暗黙にメッセージを捨てるのは危険で、捨ててよいかはアプリにしか判断できないため既定は `Disconnect`。
`Unbounded` は `outboundBufferSize` を無視する。

```kotlin
webSocketRooms(
    "/game",
    matchmaker,
    overflow = OverflowPolicy.DropOldest,
    outboundBufferSize = 16,
) { call -> call.request.queryParameters["nickname"] }
```

どの方針でも、送信に失敗した参加者は名簿から外して `onLeave` を呼ぶ。

## テストでの時間

`RoomContext.now()` はタイマーと同じ時間源を返す。時間源は `Matchmaker` の第 2 引数で差し替えられる。

```kotlin
val matchmaker = Matchmaker<String, Say, ChatEvent>(
    parentScope = backgroundScope,
    timeSource = { testScheduler.currentTime },
) { ChatRoom() }
```

## 0.1.0 に入っていないもの

- 再接続
- room id を指定しての入室、メタデータによる部屋検索
- 状態の自動同期
- 複数インスタンスへのスケールアウト
- Kotlin Multiplatform 対応（JVM のみ。ターゲットは 17）

## ライセンス

Apache License 2.0。詳細は [LICENSE](LICENSE) を参照。
