package io.github.sagawebengineer.foyer

/**
 * 参加者の識別子。
 *
 * 採番はライブラリの責務ではない。`foyer-ktor` は接続ごとに UUID を採番するが、
 * `foyer-core` を単体で使う場合は呼び出し側が任意の識別子を与えてよい。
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
