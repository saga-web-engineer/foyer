package io.github.sagawebengineer.foyer

/** Identifies a member. Must be unique within a room; uniqueness is not checked. */
@JvmInline
public value class MemberId(
    public val value: String,
)

/** A member of a room. The library only reads [id]; [data] is yours. */
public data class Member<D>(
    public val id: MemberId,
    public val data: D,
)
