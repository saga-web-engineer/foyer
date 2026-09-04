# foyer — Ktor 向け Room ライブラリ 設計

作成日: 2026-09-02

> **この設計は meguminohito-game から foyer を切り出す過程で書かれたものである。**
> 実装の途中で判断が変わった箇所があり、この文書は 0.1.0 の実装と完全には一致しない。
> 変わった判断とその理由は [adr/](adr/) に 1 判断 1 ファイルで残してある。
> 実装と食い違う記述には、以下でその都度 ADR への参照を付けた。**最終的な正はコードと ADR である。**

## 1. 背景と目的

め組のひとゲームのサーバーには、部屋の Actor・Matchmaker・WebSocket 配線という
ゲームに依存しない機構が約 230 行含まれている。これを汎用ライブラリ `foyer` として切り出し、
Maven Central に公開する。

目的は 2 つ。

1. Kotlin での公開ライブラリを持つこと
2. 並行性まわりの設計判断が読める形で残ること

2 番目が主目的である。したがって機能の広さより、**判断がコードとドキュメントから追えること**を優先する。

### 既存ライブラリの調査結果

Ktor エコシステムに room 管理の抽象を提供するものは存在しない。
公式ドキュメントを含め、標準的な回答は「`ConcurrentHashMap` か `SharedFlow` を自前で持つ」である。

他言語の先行実装は Colyseus（TypeScript）と Phoenix Channels / Presence（Elixir）。
Colyseus のライフサイクル（`onCreate` / `onJoin` / `onLeave` / `onMessage` / `onDispose`）は
本プロジェクトの `RoomCommand`（Join / Press / Leave / Timeout）とほぼ 1 対 1 で対応しており、
独立に同じ抽象へ辿り着いている。

また `kotlinx.coroutines.actor` は 2026 年時点でも `@ObsoleteCoroutinesApi` のままで代替が出ていない。
Kotlin で Actor を書く場合、Channel ループを手書きするのが現状の唯一の選択肢である。

## 2. スコープ

### やること（0.1.0）

- 部屋 = 1 コルーチンの Actor と、そのライフサイクル管理
- 参加者名簿・broadcast・切断検知
- フェーズタイマー（陳腐化した発火の破棄を含む）
- 自動マッチング（空き部屋への割り当て、満室なら新規作成、閉じた部屋の掃除）
- Ktor WebSocket への配線

### やらないこと（0.1.0 に入れない）

- 再接続（reconnect）
- room id を指定しての入室、メタデータによる部屋検索
- 状態の自動同期（Colyseus のバイナリ差分に相当するもの）
- 複数インスタンスへのスケールアウト
- Kotlin Multiplatform 対応（JVM のみ）

いずれも本ゲームが必要としない。`accepts()` がアプリ実装であるため、
room id 指定は後から `assign` に部屋の絞り込みを渡す形で非破壊的に追加できる
（実装した `assign` の引数は `(member, outbound)` の 2 つである）。

## 3. アーキテクチャ

2 モジュール構成とする。

```
        [利用側アプリケーション]
           │            │
    ┌──────────┐   ┌──────────┐
    │   ktor   │ → │   core   │
    └──────────┘   └──────────┘
       │                │
   Ktor                kotlinx-coroutines
   （直列化は利用側が選ぶ）    ← core の依存はこれだけ
```

- `foyer-core` — 依存は `kotlinx-coroutines-core` のみ
- `foyer-ktor` — `api(project(":foyer-core"))` + Ktor

### なぜ分けるのか

`core` が Ktor にも kotlinx-serialization にも依存しないことを、**コンパイラに保証させる**ため。

「Room はネットワークも直列化も知らない」という設計判断を README の努力目標にせず、
`core/build.gradle.kts` の依存が 1 行であることで示す。
`core` 内で `import io.ktor.*` や `@Serializable` を書けばビルドが落ちる。

`ktor` から `core` への依存は `api` にする。利用者が `RoomHandler` や `Member` に直接触れるため、
`implementation` にすると利用者側のコンパイルが型解決に失敗する。

## 4. `core` の公開 API

```kotlin
@JvmInline
value class MemberId(val value: String)

data class Member<D>(val id: MemberId, val data: D)
```

型引数は 3 つ。

| 引数 | 意味 | 本ゲームでの実体 |
|---|---|---|
| `D` | 参加者に紐づくデータ | `Profile(nickname)` |
| `C` | クライアントから届くメッセージ | `ClientMessage` |
| `E` | サーバーが送るイベント | `ServerMessage` |

**ライブラリは `Member.id` しか読まない。`D` の中身は一切参照しない。**
ニックネーム、スコア、準備完了フラグ、チームといった概念はライブラリの語彙に存在しない。
これが汎用性を保つための境界である。

### RoomContext — ライブラリが提供する操作

```kotlin
interface RoomContext<D, E> {
    val members: List<Member<D>>              // 入室順
    fun broadcast(event: E)
    fun broadcast(event: E, to: (Member<D>) -> Boolean)
    fun send(memberId: MemberId, event: E)
    fun scheduleTimeout(duration: Duration)
    fun cancelTimeout()
    fun closeRoom()
    fun now(): Long                            // エポックミリ秒。タイマーと同じ時間源
}
```

`broadcast` の述語版は、観戦者のように役割で送り分けたい場合の逃げ道。
述語はアプリが書くので、ライブラリは依然として `D` を読まない。

`now()` を提供するのは、タイマーと時刻が同じ時間源を共有することを保証するため。

**`now()` の時間源は注入する（実装時の変更）。** 当初この節は「テストでは仮想時間になり、
利用側が `{ testScheduler.currentTime }` を手で注入する必要がなくなる」と書いていたが、これは実現できない。
仮想時間を取れる `TestCoroutineScheduler` は `kotlinx-coroutines-test`（テスト専用アーティファクト）の型で、
`core` の本番コードから参照できないためである。

実装では `Matchmaker` のコンストラクタ第 2 引数に `timeSource: () -> Long = System::currentTimeMillis` を置き、
`Matchmaker` が `Room` へ、`Room` が `RoomContext.now()` へ配っている。
利用側はテストで Matchmaker を組み立てる 1 箇所だけ `{ testScheduler.currentTime }` を渡せばよく、
部屋ごとに注入する必要はない。

```kotlin
val matchmaker = Matchmaker<String, Say, ChatEvent>(
    parentScope = backgroundScope,
    timeSource = { testScheduler.currentTime },
) { ChatRoom() }
```

### RoomHandler — アプリが実装する状態機械

```kotlin
abstract class RoomHandler<D, C, E> {
    internal lateinit var context: RoomContext<D, E>

    protected val members: List<Member<D>> get() = context.members
    protected fun broadcast(event: E) = context.broadcast(event)
    protected fun broadcast(event: E, to: (Member<D>) -> Boolean) = context.broadcast(event, to)
    protected fun send(memberId: MemberId, event: E) = context.send(memberId, event)
    protected fun scheduleTimeout(duration: Duration) = context.scheduleTimeout(duration)
    protected fun cancelTimeout() = context.cancelTimeout()
    protected fun closeRoom() = context.closeRoom()
    protected fun now(): Long = context.now()

    abstract fun accepts(): Boolean
    abstract fun onJoin(member: Member<D>)
    abstract fun onMessage(member: Member<D>, message: C)
    abstract fun onLeave(member: Member<D>)
    abstract fun onTimeout()
}
```

インターフェース + 引数渡しではなく抽象クラスを選んだのは、利用側の呼び出しを短くするため。
`room.broadcast(...)` ではなく `broadcast(...)` と書ける。Colyseus と同じ形。

**既知のトレードオフ**: ライフサイクルフックは `public` にせざるを得ない。
Kotlin の `protected` は「サブクラス本体からのみ」呼べる可視性であり、サブクラスではない `Room` が
`handler.onJoin(...)` を呼べないため（モジュール境界の問題ではない）。
利用者が `room.onJoin(...)` を直接呼べる穴が残るが、Colyseus や Android のライフサイクルメソッドも同様で、
実害は想定していない。

**定員はライブラリが持たない。** `accepts()` がアプリ実装であり、
「5 人まで」も「待機中しか入れない」もアプリの判断である。

### Matchmaker

```kotlin
class Matchmaker<D, C, E>(
    parentScope: CoroutineScope,
    private val timeSource: () -> Long = System::currentTimeMillis,
    private val newRoom: () -> RoomHandler<D, C, E>,
) {
    suspend fun assign(member: Member<D>, outbound: SendChannel<E>): Room<D, C, E>
}
```

第 2 引数の `timeSource` が `RoomContext.now()` の時間源で、Matchmaker が各 Room へ配る
（前述の RoomContext の項「`now()` の時間源は注入する」を参照）。

`newRoom` を工場として受け取ることで、Matchmaker は「部屋を新しく作る」ことは知っていても、
それがどんな部屋かは知らない。本ゲームでは `{ MeguminoHitoRoom(topics, random) }` を渡す。

割り当ては既存の部屋へ順に `accepts()` を訊き、すべてに断られたら新規作成する。

`MemberId` の採番は利用側の責務とする。`ktor` モジュールは接続ごとに UUID を採番するが、
`core` を単体で使う場合は呼び出し側が任意の識別子を与えられる。
**ただし同じ部屋の中で一意であることは利用側が保証する。** ライブラリは重複を検査せず、
同じ id を 2 回割り当てると名簿に重複が並び、送信先は後勝ちで上書きされる
（1 本目の `SendChannel` が閉じられずに残り、`broadcast` が同じ相手へ 2 回届く）。

### 名簿の所有権

名簿はライブラリが所有する。broadcast の宛先、切断検知、Matchmaker の空き判定がすべて名簿を要求するため、
構造的にライブラリ側にしか置けない。名簿を持たない room ライブラリは汎用 Actor ヘルパーにすぎない。

`members` は入室順を保つ `List` とする。順序を必要とするアプリ（ターン制など）が導出できるようにするため。

**トレードオフ**: 名簿がライブラリ、それ以外の状態がアプリ、と所有者が分かれる。
アプリが `MemberId` をキーにした派生状態を持つ場合、名簿とずれ得る。
利用側は「常に `members` を正とし、派生状態は導出または照合する」規約で書く必要がある。README に明記する。

## 5. 並行性とライフサイクル

### スコープ階層

```
利用側の CoroutineScope
  └─ Matchmaker scope (SupervisorJob)
       ├─ Room scope ── ├─ Actor ループ
       ├─ Room scope    └─ タイマー
       └─ Room scope
```

各 Room が自分の `CoroutineScope` を持つ。タイマーは部屋のスコープの子なので、
部屋のスコープが終われば自動的に停止する。

**ただし `closeRoom()` はスコープを cancel しない（実装時の変更）。** 当初は
「`closeRoom()` はスコープを cancel するだけでよく、タイマー Job の手動管理（`timer?.cancel()`）が
不要になる」と書いていたが、実装ではどちらも残った。

- `closeRoom()` は Actor 自身のフックから呼ばれるため、そこで `scope.cancel()` すると
  正常な終了が自分自身のキャンセルになる。実装は `closed` フラグを立てて `commands.close()` するだけにし、
  Actor がループを打ち切り、`finally` で後始末をしてから最後に `scope.cancel()` する
  （[ADR 0005](adr/0005-scope-per-room.md)、[ADR 0007](adr/0007-no-obsolete-actor.md)）
- `scheduleTimeout` は同時に 1 本しかタイマーを持たない仕様なので、張り替え時の
  `timer?.cancel()` は残る。加えて、すでに発火して Channel に積まれた `Timeout` は cancel では
  取り消せないため、世代番号 `phaseId` による照合が要る（[ADR 0008](adr/0008-timer-generation.md)）

`SupervisorJob` にするのは、1 つの部屋の異常終了が他の部屋を巻き込まないようにするため。
通常の `Job` では例外が親へ伝播し、サーバー上の全部屋が停止する。

### 部屋の終了通知

Matchmaker は `job.invokeOnCompletion` で部屋の終了を受け取り、自分のコマンドとして名簿から外す。
共有可変フラグを別 Actor から読む形（`@Volatile var isClosed`）を取らない。

### 入室の直列化

`accepts()` は Room 自身の Actor ループ内で評価される。
コマンドが直列に処理されるため、同時入室で定員を超えることはない。
Matchmaker と Room の間は `CompletableDeferred<Boolean>` で往復する。

待たせている入室要求には必ず決着をつける。これを怠ると、Matchmaker が
`accepted.await()` から戻れず、以後どの割り当ても進まなくなる。決着は 2 系統ある。

- Actor 終了時に Channel へ残っていた入室要求は、`finally` で drain して `complete(false)` する
- Channel から取り出した後にアプリの `accepts()` が例外を投げた場合、その要求はもう Channel に
  無いので drain では拾えない。ループ本体の `catch` が `completeExceptionally(原因)` してから
  例外を伝播させる

Matchmaker 側も共通なのは目的である。`Channel` を閉じ、待たせている相手に必ず決着をつけてから終わる。
非対称なのは 3 点。

- **決着の中身。** Room は `complete(false)`（拒否。処理されなかっただけで異常ではない）。
  Matchmaker は `MatchmakerStoppedException`（この Matchmaker はもう回復しないという失敗）
- **置き場所。** Room はループ本体の `finally`。Matchmaker は Job の `invokeOnCompletion`（完了フック）。
  Matchmaker のループは `launch` した本体が一度も走らないまま cancel されることがあり
  （親スコープの解体が最初のディスパッチより早い場合）、そのときは `finally` を通らないが、
  Job は必ず完了するので完了フックなら通る
- **資源解放の有無。** Room の `finally` は決着に加えて `outbounds` の close と clear、`roster.clear()`、
  `scope.cancel()` まで行う。Matchmaker の完了フックが触るのは `Channel` と `CompletableDeferred` だけである。
  部屋一覧は Actor が単独で所有する状態なので、ループの外から触れば直列性が壊れるため。
  結果として `Error` でループが死んだとき、スコープの `SupervisorJob` は生きたままで既存の部屋も動き続ける。
  **生きている部屋を巻き添えにしないという意味では妥当な挙動である**が、その部屋はもう Matchmaker から
  到達できない。回収されるのは親スコープを cancel したときになる（詳細は [ADR 0007](adr/0007-no-obsolete-actor.md)）

`handleAssign` はアプリのコードを 2 か所（工場の `newRoom()` と部屋の `accepts()`）で踏むので、
そこで投げられるとループが死にうる。守りは 2 段構え。まずコマンド 1 件ごとの `try`（`assignGuarded`）が
1 件の失敗でループを死なせない。「自分が畳まれる合図」かどうかは `CancellationException` という型では
判別せず `ensureActive()` で判定し、アプリのフック由来と分かれば `AssignmentCancelledException` に
包み替えてその 1 件だけを失敗させる。それでもループが終わったときは、Job の完了フック
（`settleAbandonedCommands`）が、残っている・後から積まれる `assign` に `MatchmakerStoppedException` で
決着をつける。「1 件の失敗が他を巻き込まない」は `SupervisorJob`（部屋どうしの隔離）と
`assignGuarded`（割り当てどうしの隔離）の 2 段で担保される
（[ADR 0007](adr/0007-no-obsolete-actor.md)）。

### slow consumer

送信バッファの方針を選択可能にする。

```kotlin
enum class OverflowPolicy { Disconnect, DropOldest, Unbounded }
```

**既定は `Disconnect`（バッファ 64）**。汎用ライブラリが暗黙にメッセージを捨てるのは危険であり、
落として良いかはイベントの性質を知るアプリにしか判断できない。切断であればクライアントが再接続でき、観測もできる。

全量スナップショットを送るアプリは `DropOldest` を明示的に選ぶ。本ゲームはこれに該当する。

### 切断時の後始末

broadcast 時に送信先が閉じている参加者を検出した場合、その場で名簿を変更せず、
Room 自身のコマンドチャネルに Leave を積む。Actor の直列性を守るため。

`ktor` 側の `finally` からも Leave が送られるため二重になるが、Leave は冪等である。

## 6. `ktor` モジュール

```kotlin
inline fun <D, reified C : Any, reified E : Any> Route.webSocketRooms(
    path: String,
    matchmaker: Matchmaker<D, C, E>,
    configure: RoomsConfig<D>.() -> Unit,
)

class RoomsConfig<D> {
    fun identify(block: suspend (ApplicationCall) -> D?)
    var overflow: OverflowPolicy = OverflowPolicy.Disconnect
    var outboundBufferSize: Int = 64
}
```

### 識別は WebSocket アップグレード前に行う

`identify` は `ApplicationCall` を受け取り、参加者データ `D` を返す。`null` を返すと HTTP 400 で接続を拒否し、
WebSocket へのアップグレードを行わない。

`ApplicationCall` をそのまま渡すことで、クエリパラメータ・ヘッダ・Cookie・Ktor の `Authentication` プラグインの
いずれからでも識別できる。**ライブラリは認証の仕事に踏み込まない。**

これにより「まだ参加していない接続」という中間状態が消える。

### 接続の流れ

1. `identify(call)` を評価。`null` なら 400 を返して終了
2. WebSocket へアップグレード
3. `contentConverter` が未設定なら、その場で `CloseReason.Codes.INTERNAL_ERROR` を返して接続を閉じる
   （実装時に追加。未設定だと `receiveDeserialized` がフレームを読まずに毎回即座に例外を投げるため、
   5 の「解釈できないフレームは捨てる」に任せると CPU busy loop になる）
4. `MemberId` を採番し、`OverflowPolicy` に従った outbound Channel と送信コルーチンを起動
5. `matchmaker.assign(member, outbound)` で部屋を得る
6. 受信ループ。`receiveDeserialized<C>()` の結果を Room へ転送する。
   解釈できないフレームは無視して接続を維持する。**捕まえるのは特定の例外型ではない。**
   `contentConverter` は利用側が選ぶので、投げる例外の型をライブラリは知り得ない。実装は
   `Exception` を広く捕まえたうえで、`CancellationException`（コルーチンのキャンセル）と
   `WebsocketConverterNotFoundException`（フレームに依存しない設定エラー）だけは再送出し、
   `ClosedReceiveChannelException` はループの終了として扱う
7. `finally` で Room に Leave を送り、outbound を閉じ、送信コルーチンを cancel する。
   `assign` が例外を投げた場合（`RoomRejectedFirstMemberException`・`AssignmentCancelledException`・
   `MatchmakerStoppedException` のほか、工場や `accepts()` が投げたものがそのまま伝播してくる場合もある）
   もこの後始末を通る

### 直列化はライブラリが持たない

`install(WebSockets) { contentConverter = ... }` は利用側が行う。
ライブラリは `receiveDeserialized` / `sendSerialized` を呼ぶだけで、
kotlinx.serialization にも特定のフォーマットにも依存しない。README に前提として明記する。

正確には、`ktor` モジュールは `WebsocketConverterNotFoundException` を名指しで捕まえるために
`io.ktor:ktor-serialization` に依存している。これは `WebsocketContentConverter` という抽象を定義する
Ktor 側の基盤モジュールであって、kotlinx-serialization には依存しない（依存するのは
`ktor-serialization-kotlinx-*` の系列）。「直列化を持たない」という主張は崩れていない
（[ADR 0001](adr/0001-two-modules.md)）。

## 7. め組のひとゲームへの適用

### 移動先

| 現在 | 行き先 |
|---|---|
| `game/Room.kt` の Actor 機構（約 80 行） | `foyer-core` |
| `game/Room.kt` の状態遷移（約 190 行） | ゲームに残る（`RoomHandler` の実装になる） |
| `game/Matchmaker.kt`（60 行） | `foyer-core` |
| `game/RoomState.kt` `Judge.kt` `Topic*.kt` | ゲームに残る |
| `Sockets.kt` の配線（約 45 行） | `foyer-ktor` |
| `protocol/*.kt` | ゲームに残る |

### 消えるもの

- `RoomState` の 5 つの variant すべてから `players` フィールド
- `Player` から `outbound: SendChannel<ServerMessage>`（ドメイン型からトランスポートが抜ける）
- `ClientMessage.Join`
- `ErrorCode.ALREADY_JOINED` と `ErrorCode.NOT_JOINED`（中間状態が消えるため発生しえない）
- `Sockets.kt` の `player` / `room` の nullable 管理
- `@Volatile var isClosed`
- `phaseId` の採番と照合（ゲーム側から消えるだけで、ライブラリ内部には残る。
  [ADR 0008](adr/0008-timer-generation.md)）

削減はサーバー 819 行のうち約 230 行。

### Sockets.kt の After

```kotlin
fun Application.configureSockets() {
    install(WebSockets) {
        pingPeriod = 15.seconds
        timeout = 15.seconds
        maxFrameSize = MAX_FRAME_SIZE
        masking = false
        contentConverter = KotlinxWebsocketSerializationConverter(Json { ignoreUnknownKeys = true })
    }

    val topics = TopicRepository.load()
    val matchmaker = Matchmaker<Profile, ClientMessage, ServerMessage>(this) {
        MeguminoHitoRoom(topics, Random.Default)
    }

    routing {
        webSocketRooms("/game", matchmaker) {
            identify { call ->
                normalizeNickname(call.request.queryParameters["nickname"].orEmpty())?.let(::Profile)
            }
            // 全フェーズで全量スナップショットを送るため、古いものは捨ててよい
            overflow = OverflowPolicy.DropOldest
        }
    }
}
```

### クライアント側の変更（apps/client）

プロトコルが変わるため、フロントにも修正が必要になる。

- 接続 URL に `?nickname=...` を付ける
- `join` メッセージの送信処理を削除する
- ニックネーム不正を WebSocket のエラーフレームではなく HTTP 400 として扱う

想定 20 行程度。ライブラリ公開後、このプロジェクトを切り替える段階で行う。

## 8. テスト戦略

| 対象 | 手段 | Ktor |
|---|---|---|
| Actor の状態遷移、タイマー、close | `kotlin.test` + `runTest` の仮想時間 | 不要 |
| Matchmaker の割り当て・部屋生成・掃除 | 同上 | 不要 |
| 同時入室で定員を超えないこと | 多数の入室要求を一斉投入するストレステスト | 不要 |
| 終了時に残った入室要求が拒否されること | 同上 | 不要 |
| `OverflowPolicy` の 3 種の挙動 | 受信しない consumer を用意して検証 | 不要 |
| ハンドシェイク・識別失敗時の 400・メッセージ往復 | `testApplication` | 必要 |

テストフレームワークは `kotlin.test` に統一する。
`core` にドメインロジックが無いため property-based testing の必要性が薄く、
フレームワークを 2 つ入れる理由がない。

テスト名は日本語で記述する。この規約は本プロジェクトから引き継ぐ。

## 9. リポジトリ構成・CI・公開

1 リポジトリの Gradle マルチプロジェクトとする。

```
foyer/
  settings.gradle.kts          include(":foyer-core", ":foyer-ktor")（ディレクトリは core/ ktor/）
  gradle/libs.versions.toml
  build-logic/
    src/main/kotlin/foyer.published-library.gradle.kts
  core/
  ktor/
  .github/workflows/
    ci.yml                     PR: build + test + ktlint
    release.yml                タグ push: Central Portal へ公開
```

`build-logic/` と `.github/workflows/` はライブラリ本体を実装した後に追加した
（`docs/implementation-plan.md` の Task 9・Task 10）。**どちらも現在のリポジトリに存在する。**

- groupId: `io.github.saga-web-engineer`
- artifactId: `foyer-core`, `foyer-ktor`
- バージョンはルートで一元管理し、両モジュールを常に同一バージョンでリリースする

公開規約は `build-logic` の convention plugin に 1 回だけ書き、各モジュールが適用する。

### 公開手段

OSSRH は 2025 年 6 月末に終了しており、現在は Central Portal 経由。
Sonatype 公式の Gradle プラグインは存在しないため、`vanniktech/gradle-maven-publish-plugin` を使う。
署名・sources jar・javadoc jar・Portal へのアップロードを一括で扱える。
GPG 鍵と Portal のトークンは GitHub Secrets に置く。

実際の手順（`VERSION_NAME` の更新と README の注記の削除、タグの打ち方）は
[release.md](release.md) にまとめてある。

`ktlint` と `.editorconfig`（Kotlin は 4 スペース）は本プロジェクトの設定を引き継ぐ。

## 10. 進め方

```
1. この spec を確定させる
2. foyer リポジトリを作成し、spec をコピーして実装する
3. 本プロジェクトから composite build で参照して実際に使う
     apps/server/settings.gradle.kts に includeBuild("../../../lib/foyer")
4. 利用側の書き味を見て API を修正する（3 と 4 を数周する）
5. 固まってから Central Portal へ 0.1.0 を公開する
6. 本プロジェクトを公開版の座標に切り替え、クライアント側の変更も行う
```

**公開は最後に行う。** 公開した時点で API が凍り、以後の変更は破壊的変更として履歴に残るため。
「利用側コードが本当に簡潔になるか」の検証が本ライブラリを作る動機である以上、
その検証が済む前に公開する理由がない。

## 11. ドキュメント

主目的が「設計判断が読めること」であるため、以下を用意する。

- README — 最小の使用例、`install(WebSockets)` が前提であること、名簿の所有権に関する規約
- ADR — 判断ごとに 1 ファイル。少なくとも次を残す
  - なぜ 2 モジュールに分けたか（直列化の境界）
  - なぜ `RoomHandler` を抽象クラスにしたか
  - なぜ名簿をライブラリが所有するか
  - なぜ `OverflowPolicy` の既定を `Disconnect` にしたか
  - なぜ Room ごとに `CoroutineScope` を持つか
  - なぜ識別を WebSocket アップグレード前に行うか
  - なぜ `kotlinx.coroutines.actor` を使わないか
  - なぜタイマーの取り消しに世代番号が要るか（実装中に必要性が判明したため追加）

実際に書いたものは [adr/0001](adr/0001-two-modules.md) 〜 [adr/0008](adr/0008-timer-generation.md)。

## 12. 関連

- 本プロジェクトの Issue #15（進行中の離脱と `assignments` の不整合）は
  ゲームロジックの問題であり、本ライブラリの設計とは独立している。
  対応方針のいずれを選んでもライブラリ側の設計は変わらない。
