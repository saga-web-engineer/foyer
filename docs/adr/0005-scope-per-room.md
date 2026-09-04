# 0005. 部屋ごとに `CoroutineScope` を持つ

## 背景

部屋には少なくとも 2 本のコルーチンがある。Actor ループと、フェーズタイマー（`delay` して
`Timeout` を積むもの）である。部屋を閉じるとき、この両方を確実に止め、かつ他の部屋を巻き込まない
必要がある。

素直に書くと、全部屋を 1 つのスコープで `launch` し、タイマー `Job` を部屋ごとに手で持って
`cancel()` することになる。切り出し元の meguminohito-game はその形だった。

## 決定

スコープを 3 段にする。

```
利用側の CoroutineScope
  └─ Matchmaker scope (SupervisorJob)
       ├─ Room scope ── ├─ Actor ループ
       ├─ Room scope    └─ タイマー
       └─ Room scope
```

- `Matchmaker` は親スコープの `Job` を親に持つ `SupervisorJob` で自分のスコープを作る
- `Room` は `Matchmaker` のスコープの `Job` を親に持つ通常の `Job` で自分のスコープを作る
- Actor ループもタイマーも、その部屋のスコープから `launch` する

```kotlin
// Matchmaker
private val scope =
    CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))

// Room
private val scope =
    CoroutineScope(parentScope.coroutineContext + Job(parentScope.coroutineContext[Job]))
```

部屋の終了は、`Room.job.invokeOnCompletion` で `Matchmaker` へ伝える。

## 理由

### 上位を cancel すれば全部が畳まれる

親子関係が繋がっているので、利用側のスコープ（Ktor なら `Application`）が終われば
Matchmaker のスコープが終わり、全部屋のスコープが終わり、Actor ループもタイマーも止まる。
サーバー停止時の後始末を利用側が書く必要がない。

### タイマーが部屋の子である

タイマーは部屋のスコープから `launch` されるので、部屋のスコープを cancel すれば一緒に止まる。
Actor の終了処理（`runActor` の `finally`）は最後に `scope.cancel()` を呼ぶだけで、
予約中のタイマーが残ることがない。

```kotlin
// 予約中のタイマーは子コルーチンなのでここで一緒に止まる。
// これをしないと job が完了せず、Matchmaker が部屋を掃除できない
scope.cancel()
```

**設計時の想定からの変更点**: 当初は「`closeRoom()` はスコープを cancel するだけでよく、
タイマー `Job` の手動管理（`timer?.cancel()`）が不要になる」と考えていた。実際にはどちらも残った。

- `closeRoom()` はスコープを直接 cancel しない（後述）
- `scheduleTimeout` は同時に 1 本しかタイマーを持たない仕様なので、置き換え時に
  古い `timer?.cancel()` が要る。スコープ全体を cancel すると Actor ごと死ぬので代用できない

スコープが消したのは「部屋を閉じるときにタイマーを止め忘れる」経路であって、
タイマーの世代管理そのものではない（[ADR 0008](0008-timer-generation.md)）。

### `closeRoom()` がスコープを直接 cancel しない理由

`closeRoom()` は、自分のスコープの中で走っている Actor ループから（ハンドラのフックを通じて）
呼ばれる。ここで `scope.cancel()` を呼ぶと、部屋を閉じるという**正常な終了**が、自分自身の
`CancellationException` による終了になる。後始末の `finally` は非 suspend の処理しか含まないので
現状は走り切るが、キャンセル済みのコンテキストで走る `finally` は、将来 suspend する後始末を
1 つ足した瞬間に静かに壊れる。

そこで、cancel は異常系（[後述](#一覧への登録は最初の入室が確定してから)の、Matchmaker が
拒否された部屋を畳む経路）に取っておき、`closeRoom()` はフラグを立ててコマンド `Channel` を
閉じるだけにする。Actor ループは自分で反復を打ち切り、生きたコンテキストのまま `finally` で
後始末をしてから、最後に `scope.cancel()` する。

```kotlin
override fun closeRoom() {
    closed = true
    commands.close()
}
```

**`commands.close()` だけでは足りない。** `Channel.close()` は以後の `send` を拒否するだけで、
すでにバッファに積まれている要素は `for (command in commands)` に配り切られる。つまり閉じる指示の
直前に届いていた `Join` が、死につつある部屋にそのまま受理されてしまう。`closed` フラグを
ループの中で見て自分から `break` することで、残りは `finally` の drain 側へ落ちる。

```kotlin
for (command in commands) {
    handle(command)
    // closeRoom() は Channel を閉じるだけなので、閉じる指示が出た時点で既に
    // Channel に積まれていたコマンドまで通常どおり処理されてしまう。
    // 「閉じた後は誰も受け付けない」を守るため、ここで自分から反復を打ち切る
    if (closed) break
}
```

### なぜ `SupervisorJob` は Matchmaker 側だけか

`SupervisorJob` は「子の失敗を親へ伝播させない」ためのものである。Matchmaker のスコープをそれに
することで、1 つの部屋の Actor が例外で落ちても他の部屋と Matchmaker 自身は生き残る。通常の `Job`
だと、1 部屋の例外がサーバー上の全部屋を巻き込んで止める。

部屋のスコープは通常の `Job` でよい。部屋のスコープから `launch` されるのは Actor ループと
タイマーの 2 本だけで、どちらの失敗も「その部屋の失敗」として扱ってよいからである。
部屋の `Job` へ伝播した例外は、親である Matchmaker の `SupervisorJob` で止まる。

### 終了通知を `@Volatile var isClosed` にしない

Matchmaker は「もう使えない部屋」を一覧から外す必要がある。共有可変フラグを部屋に置き、
Matchmaker が別コルーチンから読む形（`@Volatile var isClosed`）は、動くが 2 つの点で悪い。

1. **「状態を持つのは Actor だけ」という不変条件に穴を開ける。** 一度フラグを許すと、
   次のフラグを断る理由が無くなる
2. **読んだ瞬間に古くなる。** `if (!room.isClosed) room.offerJoin(...)` は、チェックと使用の
   間に部屋が閉じ得る典型的な TOCTOU で、結局 `offerJoin` の失敗を扱う必要が残る

代わりに、部屋の終了を Matchmaker 自身のコマンドとして受け取る。

```kotlin
room.job.invokeOnCompletion { commands.trySend(MatchmakerCommand.Forget(room)) }
```

`invokeOnCompletion` のコールバックは任意のスレッドで走るが、そこでしているのは自分の `Channel` へ
`Forget` を積むことだけで、一覧の変更は Matchmaker の Actor ループの中で直列に起きる。
ロックは 1 つも要らない。

### 一覧への登録は最初の入室が確定してから

実装中に見つかった不具合がある。当初は新しく作った部屋を **最初の入室が受理される前に** `rooms` へ
加えていた。`accepts()` が契約（空の部屋には `true` を返す）を破って拒否した場合、その部屋は
一覧に残り、しかし Actor は誰も送ってこない `commands` を待ち続け、`job` は永久に完了しないので
`invokeOnCompletion` も発火しない。`assign` を呼ぶたびにコルーチンが 1 本ずつ増える無制限のリークだった。

現在は、受理されてから一覧に加え、拒否された部屋は `job.cancel()` で畳んでから
`RoomRejectedFirstMemberException` を投げる。

```kotlin
if (accepted.await()) {
    rooms += room
    command.assigned.complete(room)
} else {
    room.job.cancel()
    command.assigned.completeExceptionally(RoomRejectedFirstMemberException(...))
}
```

`invokeOnCompletion` の登録だけは `rooms` に入る前に済ませてある。`Forget` は「無ければ何もしない」
削除なので、一覧に載っていない部屋に対して飛んでも無害であり、拒否経路も含めて取りこぼしなく
後始末できる。

## トレードオフ

- **スコープが 3 段になり、`Job` の親子関係を読者が追う必要がある。** その代わり、
  「誰を cancel すれば何が止まるか」がスコープ図 1 枚で説明できる
- **部屋ごとに `Job` と `CoroutineScope` のオブジェクトが 1 組増える。** 部屋あたり数十バイトの話で、
  部屋には名簿も送信 `Channel` も付いているので比率としては無視できる
- **`closeRoom()` の効果が即時ではない。** フラグを立てて `Channel` を閉じた後、Actor が現在の
  コマンドを処理し終えてから終了処理に入る。閉じた後に `submit` した内容が処理されないことは
  保証されるが、「`closeRoom()` から戻った瞬間にもう何も起きない」ではない
- **`Room.job` が `internal`。** 利用者は部屋の終了を `Job` として観測できない。0.1.0 では
  部屋の終了を外から待つユースケースが無いため公開しない
