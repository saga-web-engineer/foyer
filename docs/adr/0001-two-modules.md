# 0001. `core` と `ktor` の 2 モジュールに分ける

## 背景

foyer は「部屋 = 1 コルーチンの Actor」という機構と、それを Ktor の WebSocket に配線する部分から成る。
1 モジュールに収めても動くものは作れる。実際、切り出し元の meguminohito-game では
Actor（`game/Room.kt`）と WebSocket の配線（`Sockets.kt`）が同じソースセットに同居していた。

しかしこのライブラリの主目的は「並行性まわりの設計判断が読めること」であり、その中心にある主張が
**「Room はネットワークも直列化も知らない」** である。1 モジュールに置くと、この主張は README に書かれた
努力目標にすぎず、誰かが Actor の中で `Frame.Text(...)` を組み立てても何も止めない。

## 決定

Gradle のマルチプロジェクトとして 2 モジュールに分ける。

- **`foyer-core`** — 依存は `kotlinx-coroutines-core` のみ。`Member` / `OverflowPolicy` /
  `RoomContext` / `RoomHandler` / `Room` / `Matchmaker`
- **`foyer-ktor`** — `api(project(":foyer-core"))` と Ktor。`Route.webSocketRooms` と `RoomsConfig`

`core/build.gradle.kts` の本番依存は次の 1 行だけである。

```kotlin
// ここに Ktor や kotlinx-serialization を足さないこと。
// 「Room はネットワークも直列化も知らない」をコンパイラに守らせるのがこのモジュールの存在理由
api(libs.kotlinx.coroutines.core)
```

`ktor` から `core` への依存は `implementation` ではなく **`api`** にする。

## 理由

### 境界をコンパイラに守らせる

`core` に Ktor が無いということは、`core` の中で `import io.ktor.*` と書いた瞬間にビルドが落ちるということ
である。設計判断がレビューの注意力ではなく依存グラフで守られる。同じことが直列化にも言える。`core` には
kotlinx-serialization が無いので、`@Serializable` を付けることも `Json.encodeToString` を呼ぶこともできない。
`E`（サーバーが送るイベント）は `core` にとって最後まで型引数のままで、その中身は一度も覗かれない。

この不変条件はテストでも裏を取っている。`foyer-ktor` のテストは kotlinx-serialization を使わず、
テキストフレームをそのまま `String` として扱う自前の `PlainTextConverter` を差し込んでいる
（`ktor/src/test/kotlin/.../PlainTextConverter.kt`）。利用側が任意の変換器を差し込めるなら、
ライブラリは直列化を持っていない。

### `foyer-ktor` が Ktor のどこに依存しているか

`foyer-ktor` の依存は `ktor-server-core`、`ktor-server-websockets`、`ktor-serialization` の 3 つ。
3 つ目は `WebsocketConverterNotFoundException` を名指しで捕まえるために要る。ここで重要なのは
`io.ktor:ktor-serialization` が **`WebsocketContentConverter` という抽象を定義するだけの基盤モジュール**
であり、kotlinx-serialization には依存しないことである（依存するのは `ktor-serialization-kotlinx-*` の系列）。
したがって「foyer は直列化を持たない」という主張は `foyer-ktor` でも崩れない。

### なぜ `api` か

利用者は `RoomHandler` を継承し、`Member<D>` を引数に受け取り、`Matchmaker` を自分で組み立てる。
これらはすべて `core` の型で、しかも `foyer-ktor` の公開シグネチャ（`Route.webSocketRooms` の
`matchmaker: Matchmaker<D, C, E>`）に現れる。`implementation` にすると `core` が利用側のコンパイル
クラスパスから外れ、`Matchmaker` を書いた行で型解決に失敗する。`api` は依存を漏らす選択だが、
ここでは「漏らす」のではなく「公開 API の一部である」ことを宣言している。

## トレードオフ

- **利用者がモジュールを 2 つ意識する。** 実害は小さい。`foyer-ktor` を入れれば `api` 依存で
  `foyer-core` も付いてくるので、通常は 1 行書けば済む
- **リリースが 2 アーティファクトになる。** バージョンはルートで一元管理し、両モジュールを常に
  同一バージョンでリリースすることで運用上の分岐を作らない
- **`core` 単体では何も配信できない。** Ktor 以外のトランスポート（gRPC や生の TCP）に繋ぐには
  利用側が配線を書くことになる。これは意図した形で、`core` と外界の接点は
  `Matchmaker.assign(member, outbound)` で部屋を得て、`Room.submit` / `Room.leave` で入力を積み、
  渡した `SendChannel<E>` から出力を読む、という 4 点だけに絞ってある
