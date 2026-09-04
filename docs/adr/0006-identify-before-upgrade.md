# 0006. 識別を WebSocket アップグレードの前に行う

## 背景

「この接続は誰か」を決める必要がある。WebSocket を使うサーバーの定番は、まず接続を張らせ、
最初のフレームとして `join` のようなメッセージを受け取って識別する形である。切り出し元の
meguminohito-game もその形で、次のものを抱えていた。

- `ClientMessage.Join`（最初に必ず送る特別なメッセージ）
- `ErrorCode.ALREADY_JOINED`（2 回送られた）
- `ErrorCode.NOT_JOINED`（送る前に他のメッセージが来た）
- ハンドラ内の `var player: Player?` / `var room: Room?`（まだ埋まっていない間の nullable 管理）

つまり **「接続はしたが、まだ参加していない」という中間状態**があり、その状態のためだけに
プロトコルとエラーコードと nullable が増えていた。

## 決定

識別を WebSocket のアップグレードより前、HTTP のリクエスト処理の段階で行う。

```kotlin
webSocketRooms("/chat", matchmaker) {
    identify { call -> call.request.queryParameters["nickname"]?.takeIf { it.isNotBlank() } }
}
```

`identify` は `ApplicationCall` を受け取り、参加者データ `D` を返す。`null` を返したら **HTTP 400**
で応答し、そこでパイプラインを打ち切る。アップグレード自体が起こらない。

実装は `route(path)` の中に route-scoped plugin を 1 つ入れ、`ApplicationCallPipeline.Plugins` の
段階でインターセプトする形にした。

```kotlin
private object IdentifyHook : Hook<suspend PipelineContext<Unit, PipelineCall>.() -> Unit> {
    override fun install(
        pipeline: ApplicationCallPipeline,
        handler: suspend PipelineContext<Unit, PipelineCall>.() -> Unit,
    ) {
        pipeline.intercept(ApplicationCallPipeline.Plugins) { handler() }
    }
}
```

識別できた場合は `AttributeKey` で `call` に載せ、`webSocket { ... }` の側で取り出す。

## 理由

### 中間状態が構文的に存在しなくなる

`webSocket { ... }` のブロックに入った時点で、参加者データはすでに `call.attributes` にある。
したがって、

- `join` メッセージは要らない（プロトコルから 1 つ消える）
- `ALREADY_JOINED` / `NOT_JOINED` は**原理的に発生しない**。表現できる状態が無いので、
  エラーコードごと消える
- ハンドラ内の nullable が消える。`val data = call.attributes[memberDataKey] as D` から始まり、
  以後 `member` も `room` も非 null で持てる

「起きないことをテストする」よりも「起こせない構造にする」方が強い。

### 失敗が HTTP のセマンティクスで表現できる

識別に失敗したときの応答が **HTTP 400** になる。これは WebSocket のクローズコードや
アプリ独自のエラーフレームより扱いやすい。

- ブラウザの `WebSocket` は接続失敗として扱えるので、クライアントは「繋がってからエラーが来た」
  ではなく「繋がらなかった」として書ける
- curl でも確認できる。テストも `client.get("/game")` で 400 を検証するだけで済む
- 認証と同じ層に乗るので、Ktor の `Authentication` プラグインを前段に置いた場合の
  401 / 403 と自然に並ぶ

### `ApplicationCall` をそのまま渡す

`identify` の引数を `ApplicationCall` そのものにしたので、クエリパラメータでもヘッダでも Cookie でも、
Ktor の `Authentication` プラグインが `call.principal()` に置いた結果からでも識別できる。

**ライブラリは認証の仕事に踏み込まない。** トークンの形式も、セッションの持ち方も、匿名を許すかも
決めない。`identify` が `D?` を返す関数であるという 1 点だけを決めている。

### なぜ `Route.intercept` ではなくカスタム `Hook` か

Ktor 3.5 で `Route` はインターフェースになり、`ApplicationCallPipeline` を継承しなくなった。
併せて `io.ktor.server.routing.intercept`（`Route` の拡張関数）が非推奨になっている。これをそのまま
使うと、Ktor が削除した時点で `foyer-ktor` がコンパイルできなくなる。

代わりに、非推奨でない public メンバーである `Pipeline.intercept` を、自前の `Hook` 経由で
route-scoped plugin から呼んでいる。標準の `onCall { ... }` を使わなかったのは、そこで得られる
`OnCallContext` の `finish()` が `internal`（名前マングリングされていて Kotlin からは実質呼べない）
だからである。`PipelineContext.finish()` は public なので、400 を返してパイプラインを打ち切る、
という意図をそのまま書ける。

## トレードオフ

- **識別の材料がハンドシェイクの HTTP リクエストに限られる。** ブラウザの `WebSocket` API は
  カスタムヘッダを付けられないため、トークンを渡す手段は実質クエリパラメータか Cookie になる。
  クエリパラメータはアクセスログに残るので、秘密情報を載せるならワンタイムのチケットにする、
  といった配慮は利用側の責任になる
- **参加者データを `call.attributes` に一度置く。** `AttributeKey<Any>` に入れて `webSocket` 側で
  `D` へキャストするため、この 1 箇所だけ型が緩む。`AttributeKey` は `path` ごとに名前を分けて
  （`"foyer.member-data.$path"`）他のエンドポイントと衝突しないようにしてある
- **Ktor の内部 API に一段近づいた。** `Hook` と `PipelineContext` を直接触っているので、
  Ktor 側のパイプラインの構造が変われば追随が要る。非推奨の `Route.intercept` に乗るよりは
  寿命が長いという判断だが、無料ではない
- **接続してからの再識別ができない。** 同じ WebSocket 接続の途中で別人になる、といったことは
  できない。0.1.0 のスコープでは必要ないため問題にしない
