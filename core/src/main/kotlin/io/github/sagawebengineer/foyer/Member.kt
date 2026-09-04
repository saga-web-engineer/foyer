package io.github.sagawebengineer.foyer

/**
 * 参加者の識別子。
 *
 * 採番は呼び出し側の責務。**同じ部屋の中で一意であること。** 重複は検査しない。
 */
@JvmInline
public value class MemberId(
    public val value: String,
)

/**
 * 部屋に属する参加者。
 *
 * [data] に何を入れるかは利用側が決める。ライブラリが読むのは [id] だけ。
 */
public data class Member<D>(
    public val id: MemberId,
    public val data: D,
)
