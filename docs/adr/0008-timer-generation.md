# 0008. タイマーの取り消しに世代番号（`phaseId`）を使う

## 背景

部屋はフェーズタイマーを 1 本持つ。`scheduleTimeout(duration)` で予約し、時間が来たら
`onTimeout()` が呼ばれる。フェーズ制のアプリでは、これが頻繁に張り替わる。
「8 秒待つ。ただし全員が答えたら即座に次のフェーズへ」という進行では、
`cancelTimeout()` と `scheduleTimeout()` がタイマーの発火と競り合う。

タイマーの実体は部屋のスコープから `launch` された子コルーチンで、`delay` した後に
自分の `Channel` へ `Timeout` を積む。

```kotlin
timer = scope.launch {
    delay(duration)
    commands.trySend(RoomCommand.Timeout(scheduledPhaseId))
}
```

ここで `timer?.cancel()` が取り消せるのは **`delay` の途中で待っているコルーチン**だけである。
`delay` を抜けて `trySend` を済ませてしまった後の `cancel()` は何も戻さない。
`Channel` に積まれた `Timeout` はキャンセル不能で、Actor へ必ず配送される。
つまり `cancel()` はレースの窓を狭めるだけで、閉じることはできない。

## 決定

部屋が世代番号 `phaseId` を持ち、**予約と取り消しの両方が世代を進める**。
発火する側は予約時点の世代を `Timeout` に載せ、受け取る側が今の世代と照合して古いものを捨てる。

```kotlin
private var timer: Job? = null
private var phaseId = 0L
```

```kotlin
override fun scheduleTimeout(duration: Duration) {
    timer?.cancel()
    phaseId += 1
    val scheduledPhaseId = phaseId
    timer = scope.launch {
        delay(duration)
        commands.trySend(RoomCommand.Timeout(scheduledPhaseId))
    }
}

override fun cancelTimeout() {
    timer?.cancel()
    phaseId += 1
    timer = null
}
```

```kotlin
private fun handleTimeout(command: RoomCommand.Timeout<D, C, E>) {
    if (command.phaseId != phaseId) return
    handler.onTimeout()
}
```

`phaseId` は `Room` の `private` なフィールドで、公開 API にも `RoomHandler` にも現れない。
アプリはフェーズの概念を自分の型で持てばよく、ライブラリの世代番号を知る必要はない。

## 理由

### `Job.cancel()` では取り消せない発火がある

順序を並べると、なぜ `cancel()` だけでは足りないかが分かる。

1. タイマーの `delay` が明ける
2. タイマーが `commands.trySend(Timeout(3))` を済ませる
3. Actor が別のコマンド（例えば「最後の 1 人が答えた」という `Message`）を処理し、
   ハンドラが `cancelTimeout()` を呼ぶ。`timer?.cancel()` は **すでに終わったコルーチン**を
   キャンセルするだけで、積まれた `Timeout(3)` には触れない
4. Actor が次に `Timeout(3)` を取り出す

世代番号が無ければ、4 で `onTimeout()` が呼ばれる。取り消したはずのフェーズの締め切りが、
次のフェーズの真ん中で発火する。あるとすれば、3 で `phaseId` が 4 に進んでいるので
`Timeout(3)` は捨てられる。**取り消し側も世代を進める**のはこのためで、
`scheduleTimeout` だけを進める実装では「取り消したのに発火する」が残る。

### 照合は Actor の中で完結する

`phaseId` を読み書きするのは `scheduleTimeout` / `cancelTimeout` / `handleTimeout` の 3 つで、
いずれも Actor ループの中から（ハンドラのフック経由で）呼ばれる。`Long` を 1 つ増やして
比較するだけなので、ロックも `@Volatile` も原子型も要らない。部屋の他の状態と同じ扱いで済む。

### `timer?.cancel()` も残す理由

世代番号があれば発火は無害化できるが、`cancel()` を消すと **無駄な `delay` が生き続ける**。
30 秒待つコルーチンが張り替えのたびに積み上がり、どれも最後には陳腐化した `Timeout` を積む。
`cancel()` は資源の節約と窓の縮小、世代番号は正しさの担保で、役割が違う。

## トレードオフ

### 単体テストで実証できない不変条件がコードに残る

**この競合は `runTest` の仮想時間では作れない。** ハンドラのフックはすべて非 suspend で、
Actor はハンドラの実行中に他のコルーチンへ譲らない。単一スレッドの決定的なスケジューラの上では、
「発火して `Channel` に積まれたが、まだ Actor が取り出していない `Timeout`」という状態を、
別のコマンドの処理と重ねて作り出せない。

結果として、**`phaseId` を完全に削除しても既存のテストはすべて通る。**
「予約し直すと古いタイマーは発火しない」も「`onTimeout` の中で予約し直しても多重発火しない」も、
`timer?.cancel()` だけで緑になる。この 2 つのテストが押さえているのはタイマーの張り替えの
振る舞いであって、世代番号そのものではない。

守っているのは、実マルチスレッドの `Dispatchers.Default` の上で、タイマーの `trySend` と
Actor のコマンド処理が別スレッドで同時に進むときのレースである。したがって、

> **「テストが落ちないから不要」という理由でこの世代番号を消してはならない。**

同じ警告を `Room.kt` のコメントにも残してある。カバレッジで守れないものを、
コメントと ADR で守っている状態であることは自覚しておく。

### タイマーは部屋あたり 1 本

`scheduleTimeout` は予約済みのタイマーを置き換える。世代番号が 1 本のカウンタなのは
この仕様に乗っているからで、複数タイマーを同時に持てるようにするなら、世代を
タイマーごとの識別子に一般化する必要がある。0.1.0 では「今のフェーズの締め切り」以外の
用途を持たないため、1 本に絞って単純さを取った。

### 陳腐化した `Timeout` は静かに捨てられる

`handleTimeout` は古い世代を黙って `return` する。ログも出さないし、アプリからも観測できない。
「タイマーを張ったのに `onTimeout` が来ない」を調べるとき、ここが候補に挙がることを
読者が知っている必要がある。0.1.0 ではライブラリにログ機構を持ち込まない方針なので、
この ADR とコード上のコメントが手掛かりになる。
