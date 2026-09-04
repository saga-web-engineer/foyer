# foyer

Ktor 向けの WebSocket ルーム管理ライブラリ。**部屋 = 1 コルーチンの Actor** で、名簿・イベント配送・
フェーズタイマー・自動マッチングをライブラリが所有する。部屋の状態は 1 本のコルーチンが単独で持ち、
入力は `Channel` 経由で直列に処理されるため、利用側はロックも `@Volatile` も書かない。

このライブラリの主目的は機能の広さではなく、**並行性まわりの設計判断が読める形で残ること**にある。
設計の全体像は [docs/design.md](docs/design.md)、個々の判断の理由は [docs/adr/](docs/adr/) を参照。

## インストール

```kotlin
dependencies {
    implementation("io.github.saga-web-engineer:foyer-ktor:0.1.0")
}
```

`foyer-ktor` は `foyer-core` を `api` 依存で引き込むので、`RoomHandler` や `Member` を使うために
`foyer-core` を明示的に足す必要はない。Ktor を使わず Actor の機構だけが欲しい場合は
`io.github.saga-web-engineer:foyer-core:0.1.0` を単体で使える。

> **0.1.0 はまだ Maven Central に公開されていない。** リポジトリ上のバージョンは `0.1.0-SNAPSHOT` で、
> 公開は利用側アプリで API を固めてから行う（[docs/design.md](docs/design.md) §10）。
> それまでは composite build（`includeBuild("../foyer")`）で参照する。
> **この注記は `VERSION_NAME` を上げるのと同じコミットで消す**（[docs/release.md](docs/release.md)）。

## 前提: 直列化は利用側が持つ

**foyer は直列化を持たない。** 何のフォーマットで話すかは利用側が決める。したがって
`install(WebSockets) { contentConverter = ... }` は利用側が必ず設定する。

```kotlin
install(WebSockets) {
    contentConverter = KotlinxWebsocketSerializationConverter(Json)
}
```

`contentConverter` を設定し忘れると、`receiveDeserialized` はフレームを 1 つも読まないまま
毎回その場で例外を投げる。`webSocketRooms` は接続時にこれを検知し、原因の分かるメッセージを付けて
`CloseReason.Codes.INTERNAL_ERROR` で接続を閉じる。ハンドシェイク直後に
「`install(WebSockets) { contentConverter = ... }` が設定されていません」で切断された場合はこれである。

## 最小の使用例

型引数は 3 つ。`D` は参加者に紐づくデータ、`C` はクライアントから届くメッセージ、
`E` はサーバーが送るイベント。**ライブラリは `Member.id` しか読まない。`D` の中身は一切参照しない。**

```kotlin
import io.github.sagawebengineer.foyer.Matchmaker
import io.github.sagawebengineer.foyer.Member
import io.github.sagawebengineer.foyer.RoomHandler
import io.github.sagawebengineer.foyer.ktor.webSocketRooms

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

// D = String（ニックネーム）、C = Say、E = ChatEvent
class ChatRoom : RoomHandler<String, Say, ChatEvent>() {
    // 定員はライブラリの概念ではない。「4 人まで」はアプリの判断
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

    // Application は CoroutineScope なので、そのまま親スコープとして渡せる。
    // 第 2 引数は時間源で、既定は System::currentTimeMillis
    val matchmaker = Matchmaker<String, Say, ChatEvent>(this) { ChatRoom() }

    routing {
        webSocketRooms("/chat", matchmaker) {
            identify { call -> call.request.queryParameters["nickname"]?.takeIf { it.isNotBlank() } }
        }
    }
}
```

`ws://localhost:8080/chat?nickname=たろう` に接続すると、空いている部屋があればそこへ、
なければ新しく作られた部屋へ自動的に割り当てられる。

### `newRoom` は部屋ごとに新しいインスタンスを返す

`Matchmaker` の最後の引数（上の例の `{ ChatRoom() }`）は、部屋を作るたびに呼ばれる。
**毎回新しい `RoomHandler` のインスタンスを返すこと。** ハンドラは 1 つの部屋に結び付き、
`members` も `broadcast` の宛先もその部屋を指すので、同じインスタンスを使い回すと配送先が入れ替わる。
foyer はこれを 2 つ目の部屋を作る時点で `IllegalStateException` にして弾く。

### `accepts()` の契約

**空の部屋に対しては `true` を返すこと。** 新しく作った部屋が最初の入室を断ると、
誰も入れる部屋を作れないまま部屋が増え続けてしまうため、`assign` は黙って再試行せず
`RoomRejectedFirstMemberException` を投げて失敗する。

### `assign` が投げるそのほかの例外

`assign` は `AssignmentCancelledException` と `MatchmakerStoppedException` も投げうる。
違いは **リトライしてよいか**。

- `AssignmentCancelledException` — この割り当て 1 件だけが失敗した。Matchmaker 自体は生きているので、リトライしてよい
- `MatchmakerStoppedException` — Matchmaker のコマンド処理ループが既に終わっている。もう回復しないので、リトライしても同じ結果になる。
  ただし既存の部屋は巻き込まない。その時点で動いている部屋はそのまま動き続けるが、もう Matchmaker からは到達できない

詳細は [ADR 0007](docs/adr/0007-no-obsolete-actor.md) を参照。

### 識別は WebSocket アップグレードの前に行われる

`identify` は `ApplicationCall` を受け取り、参加者データ `D` を返す。`null` を返すと **HTTP 400** で
接続を拒否し、WebSocket へのアップグレード自体を行わない。`ApplicationCall` をそのまま渡すので、
クエリパラメータでもヘッダでも Cookie でも、Ktor の `Authentication` プラグインの結果からでも識別できる。
**ライブラリは認証の仕事に踏み込まない。**

これにより「接続はしたがまだ参加していない」という中間状態が存在しなくなる。`join` メッセージも、
`ALREADY_JOINED` / `NOT_JOINED` のようなエラーも原理的に発生しない
（[ADR 0006](docs/adr/0006-identify-before-upgrade.md)）。

## スレッドモデル

`RoomHandler` のフック（`accepts` / `onJoin` / `onMessage` / `onLeave` / `onTimeout`）と、
そこから呼ぶ `broadcast` / `send` / `scheduleTimeout` / `cancelTimeout` / `closeRoom` / `now` は、
**すべて部屋の Actor ループから直列に呼ばれる**。同じ部屋の 2 つのフックが同時に走ることはないので、
ハンドラのフィールドはロックなしの普通の `var` で持ってよい。同時入室が `accepts()` の定員判定を
すり抜けることもない。

代わりに 2 つの制約がある。

- **フックの中でブロッキング処理をすると、その部屋だけでなく新規接続の割り当てまで止まる。**
  まず塞がるのはその部屋の Actor だが、被害はそこで終わらない。`Matchmaker` は割り当てのたびに
  既存の部屋へ順に入室を打診し、その返事を `await` して待つ。**この待ちにタイムアウトは無い。**
  したがって塞がった部屋が 1 つあると割り当てループごと停止し、その部屋とは無関係な新規接続
  ——満室の部屋を飛ばして新しい部屋が立つはずの接続でさえ——サーバー全体で待たされる。
  フックは非 suspend なので、I/O や重い計算はハンドラの外（別コルーチン）へ出す。結果を部屋へ戻す入口は
  `Room.submit(memberId, message)` しかないため、`C` にその種の内部メッセージを含める設計になる
- **`RoomContext` の操作をフックの外から呼んではならない。** 内部状態にロックを掛けていないため、
  別スレッドから触ると直列性が壊れる

部屋の外から触ってよい入口は `Room.submit(memberId, message)` と `Room.leave(memberId)` の 2 つだけで、
どちらも `Channel` に積むだけの非 suspend 関数である（部屋が閉じていれば `false` を返す）。

### 名簿の所有権 — 利用側の規約

名簿はライブラリが所有する。broadcast の宛先も、切断検知も、Matchmaker の空き判定も名簿を要求するため、
構造的にライブラリ側にしか置けない（[ADR 0003](docs/adr/0003-library-owns-roster.md)）。

その結果、名簿はライブラリ、それ以外の状態はアプリ、と所有者が分かれる。アプリが `MemberId` をキーにした
派生状態（スコアの `Map` など）を持つ場合、名簿とずれ得る。

> **規約: 常に `members` を正とし、派生状態は導出または照合すること。**

`onJoin` の時点で `members` には本人が含まれ、`onLeave` の時点ではすでに抜けている。派生状態の `Map` から
消し忘れても、`members` を正として反復していれば表示が壊れることはない。逆に `Map` を正として反復すると
幽霊の参加者が出る。`members` は入室順を保つ `List` で、呼ぶたびにコピーを返すので、保持しても後から
変化しない。

## `OverflowPolicy` の選び方

参加者ごとの送信バッファが埋まったときの振る舞いを選ぶ。既定は `Disconnect`、既定のバッファは 64。

| 方針 | 振る舞い | 向いている用途 |
|---|---|---|
| `Disconnect`（既定） | 送信に失敗させ、その参加者を切断する | イベントが差分で、1 つ落とすと状態が壊れるアプリ |
| `DropOldest` | 古いイベントを捨てる | **毎回全量スナップショットを送るアプリ**。最新の 1 通が届けば正しい |
| `Unbounded` | 捨てず、詰まらせず、無制限に溜める | メモリ使用量の責任を利用側が負えるとき |

> **`Unbounded` は `outboundBufferSize` を無視する。** バッファが無制限になるので指定しても効果がない。
> `outboundBufferSize` が効くのは `Disconnect` と `DropOldest` のときだけである。

汎用ライブラリが暗黙にメッセージを捨てるのは危険で、捨ててよいかはイベントの性質を知るアプリにしか
判断できないため、既定は `Disconnect` にしてある
（[ADR 0004](docs/adr/0004-overflow-policy-default-disconnect.md)）。

```kotlin
webSocketRooms("/game", matchmaker) {
    identify { call -> call.request.queryParameters["nickname"] }
    // 全フェーズで全量スナップショットを送るため、古いものは捨ててよい
    overflow = OverflowPolicy.DropOldest
    outboundBufferSize = 16
}
```

どの方針でも、送信に失敗した参加者は切断とみなして名簿から外し、`onLeave` を呼ぶ。
方針による差は `Channel` の作り方だけに閉じ込めてあり、`DropOldest` と `Unbounded` では
接続が閉じている場合を除いて送信は失敗しない。

## テストでの時間

`RoomContext.now()` が返す時刻は、タイマー（`scheduleTimeout`）と同じ時間源から来ることが保証されている。
時間源は `Matchmaker` のコンストラクタの第 2 引数で差し替えられるので、`runTest` の仮想時間に合わせられる。

```kotlin
val matchmaker = Matchmaker<String, Say, ChatEvent>(
    parentScope = backgroundScope,
    timeSource = { testScheduler.currentTime },
) { ChatRoom() }
```

## 0.1.0 に入っていないもの

- 再接続（reconnect）
- room id を指定しての入室、メタデータによる部屋検索
- 状態の自動同期（Colyseus のバイナリ差分に相当するもの）
- 複数インスタンスへのスケールアウト
- Kotlin Multiplatform 対応（JVM のみ。JVM ターゲットは 17）

`accepts()` がアプリ実装であるため、room id 指定は後から `assign` に部屋の絞り込みを渡す形で
非破壊的に追加できる。現在の `assign` の引数は `(member, outbound)` の 2 つである。

## 設計ドキュメント

- [docs/design.md](docs/design.md) — 全体設計
- [docs/adr/](docs/adr/) — 判断ごとの ADR
- [docs/release.md](docs/release.md) — リリース手順

| ADR | 判断 |
|---|---|
| [0001](docs/adr/0001-two-modules.md) | `core` / `ktor` の 2 モジュールに分ける |
| [0002](docs/adr/0002-abstract-room-handler.md) | `RoomHandler` をインターフェースではなく抽象クラスにする |
| [0003](docs/adr/0003-library-owns-roster.md) | 名簿をライブラリが所有する |
| [0004](docs/adr/0004-overflow-policy-default-disconnect.md) | `OverflowPolicy` の既定を `Disconnect` にする |
| [0005](docs/adr/0005-scope-per-room.md) | 部屋ごとに `CoroutineScope` を持つ |
| [0006](docs/adr/0006-identify-before-upgrade.md) | 識別を WebSocket アップグレードの前に行う |
| [0007](docs/adr/0007-no-obsolete-actor.md) | `kotlinx.coroutines.actor` を使わず Channel ループを手書きする |
| [0008](docs/adr/0008-timer-generation.md) | タイマーの取り消しに世代番号を使う |

## ライセンス

Apache License 2.0。詳細は [LICENSE](LICENSE) を参照。
