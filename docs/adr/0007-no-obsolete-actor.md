# 0007. `kotlinx.coroutines.actor` を使わず Channel ループを手書きする

## 背景

foyer の中心にある構造は Actor である。部屋も Matchmaker も「状態を単独で所有し、入力を
`Channel` 経由で直列に受け取る 1 本のコルーチン」として書かれている。

kotlinx.coroutines には、まさにこの形のための `actor { }` コルーチンビルダーがある。
しかしこれは 1.x の初期から `@ObsoleteCoroutinesApi` が付いたままで、2026 年時点でも
外れていないし、置き換えとなる公式 API も出ていない（`docs/design.md` §1 の調査結果）。
`@ObsoleteCoroutinesApi` は「将来この API は無くなるか、非互換な形で置き換わる」という宣言であり、
使うには `@OptIn` が要る。

## 決定

`actor { }` を使わず、`Channel` と `for` ループを手書きする。部屋も Matchmaker も同じ形にする。

```kotlin
// Room
private val commands = Channel<RoomCommand<D, C, E>>(Channel.UNLIMITED)

init {
    handler.context = Context()
    scope.launch { runActor() }
}
```

`Room` へ外から入力を積む口は非 suspend の `trySend` に閉じる（`submit` / `leave` / `offerJoin`）。
一方 `Matchmaker.assign` は結果の `Room` を返す必要があるので suspend で、`commands.send` を使う。
コマンドは `sealed interface`（`RoomCommand` / `MatchmakerCommand`）で表し、`when` で分岐する。
どちらも `internal` なので、コマンドの形は公開 API に漏れない。

Actor ループの終了時には `finally` で後始末をする。**ここが手書きを選ぶ実質的な理由でもある。**

```kotlin
private suspend fun runActor() {
    try {
        for (command in commands) {
            handle(command)
            if (closed) break
        }
    } finally {
        commands.close()
        // close() 後は trySend が失敗するので、drain した後に Join は入り込まない
        while (true) {
            val pending = commands.tryReceive().getOrNull() ?: break
            if (pending is RoomCommand.Join) pending.accepted.complete(false)
        }
        outbounds.values.forEach { it.close() }
        outbounds.clear()
        roster.clear()
        scope.cancel()
    }
}
```

## 理由

### 公開ライブラリの内部に obsolete API を置かない

`actor { }` が削除または非互換に変わった時点で、foyer は追随を強いられる。中身は
「`Channel` を作って `for` で回す」だけなので、自分で書いておけばその日は来ない。
`@OptIn(ObsoleteCoroutinesApi::class)` をライブラリのソースに残さずに済むのも小さくない。

### 終了時に `Join` を drain する場所が要る

`actor { }` が返すのは `SendChannel` であり、コルーチン本体が終わった後に
「積まれたまま処理されなかった要素」へ手を伸ばす場所がない。foyer にはその処理が要る。

`Matchmaker` は入室の可否を `CompletableDeferred<Boolean>` で待つ。

```kotlin
val accepted = CompletableDeferred<Boolean>()
if (room.offerJoin(command.member, command.outbound, accepted) && accepted.await()) { ... }
```

`offerJoin` が成功した（＝`Channel` に積めた）直後に部屋が閉じると、その `Join` は誰にも
処理されない。`accepted` は永久に未完了のままで、`assign` を呼んだ接続コルーチンは
`accepted.await()` から戻れない。ハンドシェイクは済んでいるのにサーバーが何も返さない、
という最悪の形の固まり方をする。だから Actor は自分の終わり際に、残った `Join` を
`complete(false)` で必ず決着させる。「終了時に残っていた入室要求は拒否される」という
テストがこれを押さえている。

`Matchmaker` 側の Actor ループに `finally` は無い。Matchmaker のスコープが畳まれるのは
親スコープ（Ktor なら `Application`）が終わるときだけで、そのときは `assign` を待っている
接続コルーチンも部屋も同じ停止に巻き込まれるため、決着をつけて返すべき相手が残らない。

### `Channel.close()` は「配送を止める」ではない

手書きにしたことで、`Channel` の意味論と正面から向き合うことになった。`close()` は
**以後の送信を塞ぐだけ**で、すでにバッファに積まれている要素は `for (command in commands)` に
配り切られる。したがって `closeRoom()` を `commands.close()` だけで済ませると、閉じる直前に
届いていた `Join` が、閉じつつある部屋にそのまま受理されてしまう。

対策は Actor ローカルなフラグ 1 つである。

```kotlin
private var closed = false
```

```kotlin
override fun closeRoom() {
    closed = true
    commands.close()
}
```

このフラグは Actor ループとその中から呼ばれるハンドラのフックからしか触られない。
つまり単一のコルーチンに閉じているので、`@Volatile` もロックも要らない。
`Room` が持つ他の状態（名簿・送信先・タイマー・世代番号）とまったく同じ扱いで、
「状態を持つのは Actor だけ」という不変条件に例外を作らない。

ループ本体で `if (closed) break` して自分から反復を打ち切れば、残ったコマンドは
`finally` の drain 側へ落ちる（[ADR 0005](0005-scope-per-room.md) も参照）。

## トレードオフ

- **定型コードを自分で持つ。** `Channel` の生成、`for` ループ、`when` の分岐、`finally` の
  後始末。合計で数十行だが、ライブラリのバグはここに出る。テストは
  `RoomJoinTest` / `RoomCloseTest` / `MatchmakerTest` に厚く置いてある
- **`Channel.close()` の意味論を読者が知っている必要がある。** 「閉じたのにまだ配られる」は
  直感に反するので、コードにコメントを残し、この ADR で説明している
- **`Channel.UNLIMITED` を選んでいるので、入力側の背圧が無い。** 送信側（`trySend`）は
  絶対に詰まらない代わりに、Actor が遅ければコマンドが無制限に溜まる。フックは非 suspend で
  短時間に終わる前提なので許容している。出力側（参加者への送信）に背圧の判断がある
  （[ADR 0004](0004-overflow-policy-default-disconnect.md)）のと対照的である
- **`closed` フラグの正しさが「単一コルーチンからしか触らない」という不変条件に依存する。**
  型では守れない。`RoomContext` の操作をフックの外から呼ばないという規約
  （KDoc と README に明記）が破られると、この前提も同時に崩れる
