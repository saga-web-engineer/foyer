# 0002. `RoomHandler` をインターフェースではなく抽象クラスにする

## 背景

アプリが書くのは部屋の状態機械である。ライブラリはそこへ 5 つのフック
（`accepts` / `onJoin` / `onMessage` / `onLeave` / `onTimeout`）を呼び、アプリはその中から
ライブラリの操作（`broadcast` / `send` / `scheduleTimeout` / `cancelTimeout` / `closeRoom` / `now`）を使う。

素直に書けば選択肢は 2 つある。

1. `interface RoomHandler` にして、各フックの引数で `context: RoomContext<D, E>` を渡す
2. `abstract class RoomHandler` にして、`context` をフィールドに持ち、委譲メソッドを生やす

1 の場合、アプリのコードは全行が `context.broadcast(...)`、`context.members` になる。
状態機械の本体は分岐と `broadcast` の連続なので、この接頭辞はほぼすべての行に付く。

## 決定

抽象クラスにする。`context` は `private` のフィールドに持ち、`protected` の委譲メソッドを並べる。
注入は `internal fun attach(context)` という 1 本の口だけに絞り、2 度目の注入は弾く。

```kotlin
public abstract class RoomHandler<D, C, E> {
    private var attached: RoomContext<D, E>? = null

    private val context: RoomContext<D, E>
        get() = checkNotNull(attached) { "RoomHandler がまだ部屋に結び付いていません。..." }

    /** 部屋を作る Room が、Actor を起動する前に 1 度だけ呼ぶ */
    internal fun attach(context: RoomContext<D, E>) {
        check(attached == null) { "この RoomHandler は既に別の部屋に結び付いています。..." }
        attached = context
    }

    protected val members: List<Member<D>> get() = context.members
    protected fun broadcast(event: E): Unit = context.broadcast(event)
    // ... send / scheduleTimeout / cancelTimeout / closeRoom / now

    public abstract fun accepts(): Boolean
    public abstract fun onJoin(member: Member<D>)
    public abstract fun onMessage(member: Member<D>, message: C)
    public abstract fun onLeave(member: Member<D>)
    public abstract fun onTimeout()
}
```

`context` は `Room` の `init` で、Actor を起動する前に注入する。

```kotlin
init {
    // 何よりも先にハンドラを押さえる。ここで失敗しても後始末の要る資源は残らない
    handler.attach(Context())
}

private val scope = /* ... */
private val commands = Channel<RoomCommand<D, C, E>>(Channel.UNLIMITED)

init {
    scope.launch { runActor() }
}
```

## 理由

### 利用側の書き味

アプリの実装は次のように書ける。

```kotlin
override fun onJoin(member: Member<String>) {
    broadcast(ChatEvent.Joined(member.data, members.size))
}
```

`context.` が全行から消える。Colyseus（TypeScript）の `Room` を継承する形と同じで、
「部屋のクラスを書いている」という感覚がそのままコードの見た目になる。

### 操作の集合そのものは `RoomContext` に残っている

抽象クラスにしたからといって `RoomContext` を消したわけではない。`Room` の内部クラス `Context` が
実装し、`RoomHandler` はそれへ委譲するだけである。つまり「ライブラリがハンドラに許す操作」の一覧は
`RoomContext` という 1 つのインターフェースに集まったままで、抽象クラスは書き味のための薄い皮に
とどまっている。

ただしこれは「操作の一覧が 1 箇所に集まっている」という意味であって、**利用者側の差し替え点ではない。**
`attached` は `private`、注入する `attach` は `internal`、`Room` のコンストラクタも `internal`、
委譲メソッドは `open` ですらないので、`foyer-core` の外から `RoomContext` をテストダブルに
差し替える経路は無い。

利用者のテストは、モックを挿すのではなく本物の部屋を動かす形になる。`Matchmaker` のコンストラクタは
public で `parentScope` と `timeSource` を受け取るので、`runTest` の `backgroundScope` と
`{ testScheduler.currentTime }` を渡せば、仮想時間の上で実際の Actor が回る。入力は
`assign` / `submit` / `leave`、観測は `assign` に渡した outbound `Channel` に届くイベントで行い、
タイムアウトは `advanceTimeBy` で進める。ハンドラの中身ではなく、ハンドラが外に出した結果を見る
テストになる。

`foyer-core` 自身のテストも `RoomContext` を差し替えてはいない。`protected` のヘルパーはサブクラス
本体からしか呼べないので、テスト用の `TestRoomHandler` はそれらを public のメソッドで包み直し、
テストのラムダから叩けるようにしている（差し替えではなく、窓を開ける方式）。

### 注入経路の露出範囲と、二重注入を弾く理由

`attached` は `private`、`attach` は `internal` なので、`foyer-core` の外からは見えない。
利用者が未注入の `context` を触る経路は無い。注入は `Room` の `init` の中で、`launch` より前に行う。
`launch` はディスパッチされるだけで即座には走らないが、順序を明示しておくことで
「フックが呼ばれるときには必ず注入済み」がコードを読むだけで分かる。

当初これは `internal lateinit var context` への代入だった。**これは静かに壊れる形だった。**
`Matchmaker` の工場（`newRoom`）が同じ `RoomHandler` のインスタンスを返すと、2 つ目の部屋の `init` が
1 つ目の `context` を無条件に上書きする。以後 `members` も `accepts()` の判定も `broadcast` の宛先も
`closeRoom()` も、すべて **最後に作られた部屋** を指す。1 つ目の部屋のフックが 2 つ目の部屋へ
broadcast するのに、例外も警告も出ない。

`lateinit` は「初期化済みか」を宣言クラスの外から問い合わせられない（`isInitialized` は
そのクラス本体からしか使えない）ため、`Room` 側では検査できない。そこで `private` のフィールドと
`internal fun attach(context)` に置き換え、2 度目の注入を `check` で弾いている。
利用者から見えるのは「工場が同じインスタンスを返すと 2 つ目の部屋を作る割り当てが
`IllegalStateException` で失敗する」という挙動で、公開 API は増えていない
（`MatchmakerTest` の「工場が同じ RoomHandler を返すと 2 つ目の部屋を作る割り当てが失敗する」が押さえている）。

## トレードオフ

### ライフサイクルフックが `public` になる

Kotlin の `protected` は「サブクラス本体からのみ」呼べる可視性である。`Room`（別クラス、別モジュールから
見れば `foyer-core` の内部）が `handler.onJoin(...)` を呼ぶ必要がある以上、フックを `protected` には
できない。したがって `accepts` / `onJoin` / `onMessage` / `onLeave` / `onTimeout` はすべて `public`。

その結果、利用者が `myRoom.onJoin(member)` を外から直接呼べる穴が残る。呼べば名簿を経由しない
イベントが飛び、Actor の直列性の外でハンドラの状態が変わる。ただし Colyseus も Android の
ライフサイクルメソッドも同じ形で、実害は想定していない。

### 委譲メソッドが二重定義になる

`RoomContext` と `RoomHandler` に同じシグネチャが 2 度書かれる。操作を増やすときは 2 箇所を直す。
現状 8 個（`members` / `broadcast` の 2 種 / `send` / `scheduleTimeout` / `cancelTimeout` /
`closeRoom` / `now`）で、増える見込みも薄いので許容する。

### 単一継承を消費する

利用者は `RoomHandler` を継承するので、別の基底クラスを持つクラスを部屋にはできない。
Kotlin ではドメインクラスが基底クラスを持つことは稀なので、実用上の制約にはならないと判断した。
