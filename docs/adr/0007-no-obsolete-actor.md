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
    scope.launch { runActor() }
}
```

`Room` へ外から入力を積む口は非 suspend の `trySend` に閉じる（`submit` / `leave` / `offerJoin`）。
一方 `Matchmaker.assign` は結果の `Room` を返す必要があるので suspend で、`commands.send` を使う。
コマンドは `sealed interface`（`RoomCommand` / `MatchmakerCommand`）で表し、`when` で分岐する。
どちらも `internal` なので、コマンドの形は公開 API に漏れない。

Actor ループの終了時には後始末をし、コマンド 1 件ごとの `try` でフックの例外に決着をつける。
**ここが手書きを選ぶ実質的な理由でもある。**

```kotlin
private suspend fun runActor() {
    try {
        for (command in commands) {
            try {
                handle(command)
            } catch (failure: Throwable) {
                // アプリのフックが投げた場合、このコマンドは既に Channel から取り出されているので
                // finally の drain では拾えない。飛行中の Join にここで決着をつけてから伝播させる。
                // 放置すると Matchmaker が accepted.await() から戻れず、以後どの割り当ても進まなくなる。
                // ただし実際にここで決着がつくのは accepts() が投げた場合だけである。onJoin は
                // accepted.complete(true) の後に呼ばれるので、この completeExceptionally は no-op に
                // なる。その場合 assign は成功して返り、返された部屋だけが下の finally で畳まれる
                if (command is RoomCommand.Join) command.accepted.completeExceptionally(failure)
                // 握り潰さない。部屋は finally で後始末して畳み、原因は割り当ての呼び出し元と
                // CoroutineExceptionHandler の両方に届ける
                throw failure
            }
            // closeRoom() は Channel を閉じるだけなので、閉じる指示が出た時点で既に
            // Channel に積まれていたコマンドまで通常どおり処理されてしまう。
            // 「閉じた後は誰も受け付けない」を守るため、ここで自分から反復を打ち切る
            if (closed) break
        }
    } finally {
        // どんな理由で Actor が終わってもここを通す。ハンドラが例外を投げた場合も含む。
        // 閉じ忘れると Matchmaker が死んだ部屋に割り当てを試み、accepted.await() から戻れなくなる
        commands.close()
        // close() 後は trySend が失敗するので、drain した後に Join は入り込まない
        while (true) {
            val pending = commands.tryReceive().getOrNull() ?: break
            if (pending is RoomCommand.Join) pending.accepted.complete(false)
        }
        // 送信 Channel を閉じることが、ktor 側で WebSocket を閉じる合図になる
        outbounds.values.forEach { it.close() }
        outbounds.clear()
        roster.clear()
        // 予約中のタイマーは子コルーチンなのでここで一緒に止まる。
        // これをしないと job が完了せず、Matchmaker が部屋を掃除できない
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
という最悪の形の固まり方をする。

だから Actor は、待たせている `Join` に必ず決着をつけてから終わる。決着は 2 系統ある。

- **終了時に積まれたまま残っていた `Join`** は、`finally` の drain が `complete(false)` する。
  処理されなかっただけで異常ではないので、拒否として返す
- **飛行中に失敗した `Join`** は、ループ本体の `catch` が `completeExceptionally(原因)` する。
  `Channel` から取り出した後にアプリの `accepts()` が投げた場合、そのコマンドはもう `Channel` に
  無く、`finally` の drain では拾えない。ここで原因を握り潰して `complete(false)` にすると、
  アプリのバグが「満室でした」に化けてしまう

この `catch` で実際に決着がつくのは **`accepts()` が投げた場合だけ** である。`onJoin` は
`accepted.complete(true)` の後に呼ばれるので、そこで投げられても `completeExceptionally` は no-op に
なり、`assign` は成功して返る。呼び出し元が受け取るのは **既に畳まれた部屋** で、`submit` は false を
返し、送信 `Channel` は閉じている。この非対称は `Matchmaker.assign` の KDoc にも書いてある。

「終了時に残っていた入室要求は拒否される」（`RoomCloseTest`）と
「`accepts` が例外を投げても割り当ての呼び出し元は固まらず失敗する」（`MatchmakerTest`）が、
それぞれの経路を押さえている。

### `Matchmaker` はコマンド 1 件ごとの `try` と Job の完了フックで守る

Matchmaker のループが終わる経路は 2 つある。

1. 親スコープ（Ktor なら `Application`）の解体による cancel
2. `handleAssign` から投げられた例外

`handleAssign` はアプリのコードを 2 か所で踏む —— 工場の `newRoom()` と、部屋の `accepts()`
（`accepted.await()` 経由で例外が渡ってくる）。そこで投げられるとループのコルーチンごと異常終了するが、
`commands` は `Channel.UNLIMITED` で、閉じなければループが死んだ後も送信だけは成功し続ける。結果、
失敗したその 1 件だけでなく **以後のすべての `assign` が `assigned.await()` から戻れなくなる**。

対処は 2 段構えである。**コマンド 1 件ごとの `try`** で 1 件の失敗ではループを死なせず、
それでもループが終わったときのために **Job の完了フック** が残った `Assign` に決着をつける。

```kotlin
private suspend fun assignGuarded(command: MatchmakerCommand.Assign<D, C, E>) {
    try {
        handleAssign(command)
    } catch (failure: Throwable) {
        try {
            currentCoroutineContext().ensureActive()
        } catch (cancellation: CancellationException) {
            // 本当に自分が畳まれている。待っている相手に決着をつけてから反復を抜ける
            val stopped = stoppedException(cancellation)
            // failure がアプリ由来で、その直後に cancel が来た順序でも真の原因を残す
            if (failure !== cancellation) stopped.addSuppressed(failure)
            command.assigned.completeExceptionally(stopped)
            throw cancellation
        }

        // 自分は生きている。アプリ由来の失敗なので、この 1 件だけ失敗させて次のコマンドへ進む
        command.assigned.completeExceptionally(callerFacing(failure))
        if (failure is Error) throw failure
    }
}
```

#### 「ループが畳まれる合図」を例外の *型* で判別してはいけない

以前ここは `catch (cancellation: CancellationException)` を経路 1 の合図として扱っていた。
**これは誤りだった。** JVM では `kotlin.coroutines.cancellation.CancellationException` は
`java.util.concurrent.CancellationException` の typealias なので、アプリのフックが投げるものも
まったく同じ型で届く。フックの中の `runBlocking { withTimeout(...) { ... } }` が投げる
`TimeoutCancellationException`、キャンセル済みの `Future.get()`、`CompletableFuture` 系がすべて該当する。

そのとき起きることはこうだった。`accepts()` が `CancellationException` を投げる →
`Room` のループ本体の `catch` が `accepted.completeExceptionally(それ)` → `Matchmaker` の
`accepted.await()` が同じものを再送出 → 型だけを見て「自分が畳まれる合図」と誤読して再送出 →
ループは「キャンセル」として静かに完了し、`CoroutineExceptionHandler` にもログにも何も出ないまま
**Matchmaker 全体が永久停止する**。つまり経路 2 の例外が経路 1 に化け、塞いだはずの欠陥が再発する。

判別は型ではなく **実際に自分が畳まれているか** で行う。それに答えるのは
`currentCoroutineContext().ensureActive()` である。

ただしこの分岐は `failure`（`handleAssign` が投げたもの）を捨てて `MatchmakerStoppedException` に
置き換える。`accepts()` が `IllegalArgumentException` を投げた直後に親スコープが cancel された順序だと、
アプリの真の原因が `completeExceptionally` にも `CoroutineExceptionHandler` にも渡らず消えてしまう。
窓は狭いが、`addSuppressed` に載せて診断可能性だけは残す。

#### 他人の `CancellationException` を呼び出し元へ素通ししない

kotlinx はコルーチンの外へ出た `CancellationException` を「そのコルーチン自身のキャンセル」として扱い、
親にも `CoroutineExceptionHandler` にも伝えない。だから `assigned.completeExceptionally(他人のキャンセル)`
は、自分ではキャンセルされていない呼び出し元を **何のログも残さないまま静かに終了させる**。ktor 層なら
`webSocket { }` が理由不明のまま閉じ、`sender` の `close(CloseReason(NORMAL, "room closed"))` も走らない。

そこで公開する例外を 2 つだけ足し、包み替えて渡す。

- `AssignmentCancelledException` —— アプリのフックが `CancellationException` を投げた。
  Matchmaker は生きているので、次の割り当ては通常どおり処理される
- `MatchmakerStoppedException` —— ループが既に終わっている（親スコープの cancel、または `Error`）。
  この Matchmaker はもう回復しない

「アプリの例外はラップせず伝播させる」という方針の例外はこの 2 つだけで、理由は
**そのままだと観測不能になるから** である。

#### `Error` は握らない

`OutOfMemoryError` や `StackOverflowError` まで飲み込んでループを続けるのは `Room` と非対称なので、
`Room` と同じく再送出してループを畳む。以後の `assign` は完了フックが
`MatchmakerStoppedException` として返す。

### `Room` の `finally` と `Matchmaker` の完了フック

`Matchmaker` にも、待たせている相手への決着を終わり際に一括でつける場所が要る。`commands` を
閉じないままループが死ぬと `Channel.UNLIMITED` への送信は成功し続け、**その割り当ての呼び出し元は
永久に固まる**。`Matchmaker` の public なコンストラクタは任意の `parentScope` を受け取り、`assign` は
任意のコルーチンから呼べるので、「呼び出し元も同じ停止に巻き込まれているはず」は API が保証していない。

```kotlin
init {
    val actor = scope.launch { /* for (command in commands) { ... } */ }
    actor.invokeOnCompletion { cause -> settleAbandonedCommands(cause) }
}

private fun settleAbandonedCommands(cause: Throwable?) {
    commands.close()
    // close() 後の send は例外になるので、drain した後に Assign は入り込まない
    while (true) {
        val pending = commands.tryReceive().getOrNull() ?: break
        if (pending is MatchmakerCommand.Assign) {
            pending.assigned.completeExceptionally(stoppedException(cause))
        }
    }
}
```

閉じた後の `assign` は `commands.send` が `ClosedSendChannelException` になるので、`assign` 側でも
これを `MatchmakerStoppedException` に変えて返す。**どちらの順序でも呼び出し元は待たされない。**

`Room` の `finally` と共通なのは目的である。どちらも「`Channel` を閉じて、以後の送信を黙って
成功させない」「待たせている相手に必ず決着をつけてから終わる」。非対称なのは 3 点。

- **決着の中身。** `Room` は `complete(false)`（＝拒否。処理されなかっただけで異常ではない）、
  `Matchmaker` は `MatchmakerStoppedException`（＝この Matchmaker はもう回復しないという失敗）
- **置き場所。** `Room` はループ本体の `finally`、`Matchmaker` は Job の完了フック。
  `Matchmaker` のループは `launch` した本体が **一度も走らないまま cancel されることがある**
  （親スコープの解体が最初のディスパッチより早い場合）。そのとき `finally` は通らないが、Job は必ず
  完了するので完了フックなら通る。`Room` が同じ状況になったときは、その部屋の `Join` を待っているのは
  同じスコープの `Matchmaker` だけで、そちらも同じ cancel に巻き込まれているため、決着をつけるべき
  相手が残らない
- **資源解放の有無。** `Room` の `finally` は決着に加えて `outbounds.close()` / `outbounds.clear()` /
  `roster.clear()` / `scope.cancel()` という資源の解放までやるが、`settleAbandonedCommands` が触るのは
  `Channel` と `CompletableDeferred` だけである。部屋一覧（`rooms`）は Actor が単独で所有する状態なので、
  ループの外から触れば直列性が壊れる。結果として `Error` でループが死んだとき、スコープの
  `SupervisorJob` は生きたままで、既存の部屋も動き続ける（`room.submit(...)` は true を返す）。
  **生きている部屋を巻き添えにしないという意味では妥当な挙動である**（`SupervisorJob` を選んだ意図と同じ）。
  ただしその部屋はもう `Matchmaker` から到達できない。部屋一覧を読むループが居らず、部屋が閉じたときの
  `Forget` も閉じた `Channel` に落ちるので、回収されるのは親スコープを cancel したときである

これで「1 件の失敗が他を巻き込まない」が 2 段になる。スコープの `SupervisorJob` が部屋どうしを
隔離し（1 つの部屋の異常終了で他の部屋が止まらない）、`assignGuarded` が割り当てどうしを隔離する
（1 件の割り当ての失敗で以後の割り当てが止まらない）。そのうえで、どうしてもループが終わるときは、
完了フックが「固まる」を「原因の分かる失敗」に変える。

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

- **定型コードを自分で持つ。** `Channel` の生成、`for` ループ、`when` の分岐、終わり際の後始末
  （`Room` は `finally`、`Matchmaker` は Job の完了フック）、コマンド 1 件ごとの例外の受け止め。
  合計で数十行だが、ライブラリのバグはここに出る。
  テストは `RoomJoinTest` / `RoomCloseTest` / `MatchmakerTest` に厚く置いてある
- **`Channel.close()` の意味論を読者が知っている必要がある。** 「閉じたのにまだ配られる」は
  直感に反するので、コードにコメントを残し、この ADR で説明している
- **フックがブロックすると、その部屋を越えて `Matchmaker` まで止まる。** `handleAssign` は
  既存の部屋へ順に `offerJoin` し、`accepted.await()` で返事を待つ。**この待ちにタイムアウトは無い。**
  ある部屋の Actor がフックの中のブロッキング処理で塞がると、その `accepted` は完了せず、
  割り当てループ全体が停止する。満室のその部屋とは無関係な新規接続——新しい部屋が立つはずの
  接続でさえ——待たされる。`Dispatchers.Default` の上で部屋の `onMessage` に `Thread.sleep(3000)` を
  置くと、そのあいだ次の `assign` は戻らない。0.1.0 では `await` にタイムアウトを付けない
  （設定項目が 1 つ増えるうえ、「打診したが返事の来ない部屋」という中間状態を扱う必要が出る）。
  代わりに「フックはブロックしない」を規約とし、被害範囲まで含めて README と `RoomHandler` の
  KDoc に明記している
- **`Channel.UNLIMITED` を選んでいるので、入力側の背圧が無い。** 送信側（`trySend`）は
  絶対に詰まらない代わりに、Actor が遅ければコマンドが無制限に溜まる。フックは非 suspend で
  短時間に終わる前提なので許容している。出力側（参加者への送信）に背圧の判断がある
  （[ADR 0004](0004-overflow-policy-default-disconnect.md)）のと対照的である
- **`closed` フラグの正しさが「単一コルーチンからしか触らない」という不変条件に依存する。**
  型では守れない。`RoomContext` の操作をフックの外から呼ばないという規約
  （KDoc と README に明記）が破られると、この前提も同時に崩れる
