# 0004. `OverflowPolicy` の既定を `Disconnect` にする

## 背景

参加者ごとに送信 `Channel` を 1 本持ち、Actor から `trySend` でイベントを積んで、
別コルーチンが WebSocket へ書き出す。相手のネットワークが遅い、あるいはブラウザのタブが
バックグラウンドで止まっていると、書き出しが追いつかずバッファが埋まる。いわゆる slow consumer である。

このときの選択肢は 3 つしかない。

1. **詰まらせる** — Actor が送信で待つ。1 人の遅い参加者が部屋全体を止める。**採らない**
2. **捨てる** — バッファが溢れたら古いイベントを落とす
3. **切る** — 送信に失敗させ、その参加者を退室させる

1 は論外である。部屋 = 1 コルーチンという構造では、Actor が 1 人のために止まると
その部屋の全員が止まる。しかも被害はその部屋で終わらない。`Matchmaker` は割り当てのたびに
既存の部屋へ入室を打診してタイムアウト無しで返事を待つので、塞がった部屋が 1 つあると
無関係な新規接続まで待たされる（[ADR 0007](0007-no-obsolete-actor.md) のトレードオフを参照）。だから `Room` からの送信は常に非 suspend の `trySend` であり、
残る判断は「溢れたときに捨てるか切るか」だけになる。

## 決定

`OverflowPolicy` として 3 つを提供し、**既定を `Disconnect`、既定のバッファサイズを 64** にする。

```kotlin
public enum class OverflowPolicy { Disconnect, DropOldest, Unbounded }
```

方針による差は `Channel` の作り方だけに閉じ込める。

```kotlin
public fun <E> createChannel(bufferSize: Int = DEFAULT_OUTBOUND_BUFFER_SIZE): Channel<E> =
    when (this) {
        Disconnect -> Channel(bufferSize, BufferOverflow.SUSPEND)
        DropOldest -> Channel(bufferSize, BufferOverflow.DROP_OLDEST)
        Unbounded -> Channel(Channel.UNLIMITED)
    }
```

`Room` 側は方針を知らない。`trySend` が失敗したら切断とみなす、という 1 本のルールだけを持つ。

```kotlin
val outbound = outbounds[memberId] ?: return
if (outbound.trySend(event).isSuccess) return
outbound.close()
commands.trySend(RoomCommand.Leave(memberId))
```

## 理由

### 暗黙にメッセージを捨てるのは汎用ライブラリの権限を超える

イベントを 1 つ落としてよいかは、そのイベントが何であるかを知らないと決められない。

- **差分イベント**（「3 番のカードが表になった」）は、1 つ落ちると以後の状態がすべてずれる。
  捨てるのは静かなデータ破壊で、しかも被害は落とした瞬間ではなく後から現れる
- **全量スナップショット**（毎回「盤面はこうです」を送る）は、途中の何通が落ちても最新の 1 通が
  届けば正しい。捨ててよい

foyer は `E` の中身を一切読まないので、どちらであるかを知り得ない。知らない側が既定で捨てる判断を
するのは越権である。**捨ててよいかは、イベントの性質を知っているアプリにしか判断できない。**

### 切断は観測できる失敗である

`Disconnect` を選んだ場合に起きることは明快で、しかも全部見える。

- 参加者の送信 `Channel` が閉じ、`Room` に `Leave` が積まれ、`onLeave` が呼ばれる
- 送信コルーチンが `CloseReason.Codes.NORMAL` で WebSocket を閉じる
- クライアントは切断を検知でき、再接続できる
- アプリは `onLeave` として観測でき、他の参加者にも通知できる

一方 `DropOldest` を既定にした場合の失敗は、誰にも見えない。ログにも出ず、`onLeave` も呼ばれず、
ただクライアントの表示だけが少しずつ現実とずれていく。**気づける失敗の方が、気づけない不整合より良い。**

### `Unbounded` を用意する理由

`Unbounded` は捨てず、詰まらせない代わりに、遅い参加者 1 人がメモリを食い続ける。それでも用意したのは、
「絶対に落とせないが、切断もできない」ケース（数が少なく信頼できるクライアントだけが繋ぐ管理画面など）が
あり得るからである。メモリ使用量の責任は利用側が負う、と KDoc に明記してある。

### バッファ 64 の根拠

64 は「一瞬の詰まりは吸収するが、明らかに遅れている相手を長く抱え込まない」ための値で、
理論的な最適値ではない。実測に基づく数字ではないので、`outboundBufferSize` で調整可能にしてある。

## トレードオフ

- **既定のままだと、一瞬の遅延で参加者が落ちうる。** バッファ 64 を一気に超えるほどイベントを
  出すアプリでは、正常な参加者が切られる。その場合は `outboundBufferSize` を上げるか、
  イベントの粒度を見直すか、`DropOldest` へ切り替える判断をアプリがすることになる
- **`DropOldest` と `Unbounded` では切断検知が弱まる。** この 2 つでは、接続が閉じている場合を
  除いて `trySend` は失敗しない。したがって「バッファ溢れによる切断」は起きず、切断検知は
  相手の `Channel` が閉じたときだけになる。遅い参加者を検知する仕組みとしては
  `Disconnect` の方が強い
- **3 つの方針を公開 API に持つ。** 選択肢が増えると利用者が迷う。README に選び方の表を置き、
  「毎回全量スナップショットを送るなら `DropOldest`、それ以外は既定のまま」という 1 行で
  済むようにしてある
