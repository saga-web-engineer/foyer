# foyer — Ktor 向け Room ライブラリ 設計

作成日: 2026-09-02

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
room id 指定は後から `assign(member, filter)` として非破壊的に追加できる。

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
- `foyer-ktor` — `api(project(":core"))` + Ktor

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
テストでは仮想時間になり、利用側が `{ testScheduler.currentTime }` を手で注入する必要がなくなる。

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
Kotlin の `protected` は別モジュールのライブラリ側から呼べないため。
利用者が `room.onJoin(...)` を直接呼べる穴が残るが、Colyseus や Android のライフサイクルメソッドも同様で、
実害は想定していない。

**定員はライブラリが持たない。** `accepts()` がアプリ実装であり、
「5 人まで」も「待機中しか入れない」もアプリの判断である。

### Matchmaker

```kotlin
class Matchmaker<D, C, E>(
    scope: CoroutineScope,
    private val newRoom: () -> RoomHandler<D, C, E>,
) {
    suspend fun assign(member: Member<D>, outbound: SendChannel<E>): Room<D, C, E>
}
```

`newRoom` を工場として受け取ることで、Matchmaker は「部屋を新しく作る」ことは知っていても、
それがどんな部屋かは知らない。本ゲームでは `{ MeguminoHitoRoom(topics, random) }` を渡す。

割り当ては既存の部屋へ順に `accepts()` を訊き、すべてに断られたら新規作成する。

`MemberId` の採番は利用側の責務とする。`ktor` モジュールは接続ごとに UUID を採番するが、
`core` を単体で使う場合は呼び出し側が任意の識別子を与えられる。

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

各 Room が自分の `CoroutineScope` を持つ。`closeRoom()` はスコープを cancel するだけでよく、
タイマーは子なので自動的に停止する。タイマー Job の手動管理（`timer?.cancel()`）が不要になる。

`SupervisorJob` にするのは、1 つの部屋の異常終了が他の部屋を巻き込まないようにするため。
通常の `Job` では例外が親へ伝播し、サーバー上の全部屋が停止する。

### 部屋の終了通知

Matchmaker は `job.invokeOnCompletion` で部屋の終了を受け取り、自分のコマンドとして名簿から外す。
共有可変フラグを別 Actor から読む形（`@Volatile var isClosed`）を取らない。

### 入室の直列化

`accepts()` は Room 自身の Actor ループ内で評価される。
コマンドが直列に処理されるため、同時入室で定員を超えることはない。
Matchmaker と Room の間は `CompletableDeferred<Boolean>` で往復する。

Actor 終了時には、Channel に残った入室要求を drain して `complete(false)` する。
これを怠ると、Matchmaker が終了済みの部屋への割り当てで永久に待つ。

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
3. `MemberId` を採番し、`OverflowPolicy` に従った outbound Channel と送信コルーチンを起動
4. `matchmaker.assign(member, outbound)` で部屋を得る
5. 受信ループ。`receiveDeserialized<C>()` の結果を Room へ転送する
   デシリアライズ失敗（`WebsocketDeserializeException` / `SerializationException`）は無視して接続を維持する
6. `finally` で Room に Leave を送り、outbound を閉じ、送信コルーチンを cancel する

### 直列化はライブラリが持たない

`install(WebSockets) { contentConverter = ... }` は利用側が行う。
ライブラリは `receiveDeserialized` / `sendSerialized` を呼ぶだけで、
kotlinx.serialization にも特定のフォーマットにも依存しない。README に前提として明記する。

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
- `phaseId` の採番と照合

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
  settings.gradle.kts          include(":core", ":ktor")
  gradle/libs.versions.toml
  build-logic/
    src/main/kotlin/foyer.published-library.gradle.kts
  core/
  ktor/
  .github/workflows/
    ci.yml                     PR: build + test + ktlint
    release.yml                タグ push: Central Portal へ公開
```

- groupId: `io.github.saga-web-engineer`
- artifactId: `foyer-core`, `foyer-ktor`
- バージョンはルートで一元管理し、両モジュールを常に同一バージョンでリリースする

公開規約は `build-logic` の convention plugin に 1 回だけ書き、各モジュールが適用する。

### 公開手段

OSSRH は 2025 年 6 月末に終了しており、現在は Central Portal 経由。
Sonatype 公式の Gradle プラグインは存在しないため、`vanniktech/gradle-maven-publish-plugin` を使う。
署名・sources jar・javadoc jar・Portal へのアップロードを一括で扱える。
GPG 鍵と Portal のトークンは GitHub Secrets に置く。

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

## 12. 関連

- 本プロジェクトの Issue #15（進行中の離脱と `assignments` の不整合）は
  ゲームロジックの問題であり、本ライブラリの設計とは独立している。
  対応方針のいずれを選んでもライブラリ側の設計は変わらない。
