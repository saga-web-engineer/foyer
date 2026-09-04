package io.github.sagawebengineer.foyer

/**
 * 参加者の識別子。
 *
 * 採番はライブラリの責務ではない。`foyer-ktor` は接続ごとに UUID を採番するが、
 * `foyer-core` を単体で使う場合は呼び出し側が任意の識別子を与えてよい。
 *
 * **ただし同じ部屋の中では一意であること。** ライブラリは重複を検査しない。同じ id で 2 回
 * 割り当てると、名簿に同じ id が 2 つ並び、送信先の対応表は後勝ちで上書きされる。
 * 1 本目の `SendChannel` は誰にも閉じられないまま残り、`broadcast` は同じ相手へ 2 回送る。
 * `foyer-ktor` は接続ごとに UUID を採番するのでこの状態にはならない。
 */
@JvmInline
public value class MemberId(
    public val value: String,
)

/**
 * 部屋に属する参加者。
 *
 * `data` に何を入れるかは利用側が決める。**ライブラリは [id] しか読まない。**
 * ニックネームもスコアもチームもライブラリの語彙には存在しない。これが汎用性を保つための境界である。
 */
public data class Member<D>(
    public val id: MemberId,
    public val data: D,
)
