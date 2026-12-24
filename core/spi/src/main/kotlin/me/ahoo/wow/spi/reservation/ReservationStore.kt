/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.spi.reservation

import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.decide.ReservationTenancy
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.time.Duration

/**
 * Reserved keys: uniqueness across aggregate instances, such as a user name unique within a tenant
 * (documentation/designs/01-programming-model.md §7; 9.x `PrepareKey`).
 *
 * A key is unique within its [ReservationScope]: one aggregate type, one tenant (or [ReservationScope.SYSTEM_TENANT]
 * for keys unique across the type's tenants) and one namespace. A store never sees the key itself, an email or a user
 * name: every operation names it by its digest ([ReservationScope.digestOf]), and refuses a text that is none before it
 * writes anything ([ReservationKey.requireDigest]). A key is held by at most one owner, an aggregate of that
 * type ([AggregateRef], compared field by field). The aggregate type is the unit of placement: its
 * reservations live with its log, so two aggregate types that use the same namespace never conflict; a key that must be
 * unique across aggregate types is modelled as an aggregate of its own that holds those keys. A decision reserves it **pending** with a short time to live, and confirms
 * it once its events are appended: a process that crashes between reserving and appending leaves only a
 * pending reservation that expires, never a key held for good. A confirmed reservation never expires; it ends only
 * when its owner releases it.
 *
 * Several attempts of one owner may reserve one key at once (a handover, a forward that timed out, a later command
 * that reserves the key again): a reservation records each attempt that reserved it, its **holds**
 * ([ReservationHold]), each with the version its stream commits at and its own expiry, and an attempt whose events are
 * surely not appended, or that releases the key again in the decision that reserved it, [abandon]s only its own hold.
 * The key stays reserved while another attempt still holds it, and a confirmed key is never freed by an abandon.
 *
 * A pending reservation that expired is not free for the taking: its attempt may have committed while nothing confirmed
 * it yet (a crash after the append, an append answered unknown that did commit), and a committed fact never loses its
 * key to an expiry. So [reserve] never hands another owner's expired pending reservation over: it
 * reports it ([ReserveOutcome.Expired]), the caller finds out from the log whether the attempts that hold it committed,
 * and only then [takeOver]s the key from exactly that reservation, or renews it there for the owner that committed it.
 * [confirm] is the one exception: it is called for a fact already committed, which gets its key back from an expired
 * pending reservation of another owner without a lookup. An owner's own reservation, live or expired, keeps the holds
 * of its earlier attempts, any of which may have committed.
 *
 * A confirmed reservation records the [version] of its owner's fact that last confirmed it, and a release names the
 * version of the fact that gave the key up: a release frees only a key no later fact confirmed, so a subscription
 * replaying an old rename (`A→B`, then `B→A`) never frees the key a later fact of the owner confirmed again. Neither
 * a confirm nor a release by a fact at a version gives up the hold of an attempt at a later version (#8497): that
 * attempt reserved the key again after the fact, and may commit with it, so the key stays its own until it confirms or
 * gives it up.
 *
 * Every operation that changes a reservation names its owner and does nothing for anyone else. Expiry is judged by
 * the implementation's clock, so the nodes sharing a store need clocks that agree within a small fraction of the
 * time to live.
 *
 * **Adjacent-minor format rules for `holds`**:
 * - Any field added to a stored [ReservationHold] element within the same `wow_format` must be optional/defaulted.
 * - [takeOver] matches an expired pending reservation without requiring literal full-document equality across unknown
 *   fields of `holds`, so an additive hold field written by a newer minor never deadlocks an older minor's takeover.
 * - Because an older minor's read-modify-write on a reservation (`reserve`, `takeOver` renewal, `abandon`, `confirm`,
 *   `release`) rewrites `holds` with only the fields it models, any new field added to `holds` within the same
 *   `wow_format` must tolerate being dropped by an older node during a mixed-minor rollout (or wait for a `wow_format`
 *   increment).
 *
 * It keeps the rules every port of a [Store][me.ahoo.wow.spi.store.Store] keeps.
 */
@WowSpi
interface ReservationStore {
    /**
     * Reserves the key of [digest] in [scope] for [owner]'s [attempt], its hold expiring after [ttl]. A key held by no one is taken:
     * pending, its only hold the attempt's. When [owner] holds the key pending, live or expired, the attempt's hold
     * joins its holds and the later expiry is kept: an earlier attempt's hold stays, as that attempt may have committed
     * with the key. When [owner] holds it confirmed, it stays confirmed and the attempt's hold joins its holds, so that a
     * release by an earlier fact leaves the key to this attempt. Another owner's reservation is left as it is, live or
     * expired: an expired pending one is only reported, never taken, since its attempt may have committed ([takeOver]).
     *
     * @return [ReserveOutcome.Reserved] with the reservation [owner] now holds; [ReserveOutcome.Held] when another
     *   owner's live reservation holds the key; [ReserveOutcome.Expired] when another owner's expired pending
     *   reservation does.
     */
    suspend fun reserve(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
    ): ReserveOutcome

    /**
     * Takes the key of [digest] in [scope] over from [expired], a pending reservation that [reserve] reported expired, for [owner]'s
     * [attempt], pending for [ttl]: only while the key is still held by exactly that reservation, the same owner with
     * the same expiry and the same holds, and still expired. A key that changed in between (renewed, confirmed, given up, taken by someone
     * else) is left as it is. The caller takes over only a key whose holds it found surely not committed with it;
     * [owner] may be [expired]'s own, renewing it for the attempt that committed: its holds then stay, any of which
     * may have committed too, the attempt's renewed ([Reservation.holdsTakenOverBy]).
     *
     * @return the reservation [owner] now holds, the attempt's hold its only one (or, renewed, among its own); null when the key is no longer held by
     *   [expired], to be reserved again.
     */
    suspend fun takeOver(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
        ttl: Duration,
        expired: Reservation,
    ): Reservation?

    /**
     * Abandons [owner]'s [attempt] on the key of [digest]: an attempt whose events are surely not appended, or whose
     * decision released the key again after reserving it. Removes its hold from [owner]'s reservation, pending or
     * confirmed, and frees a pending one once no hold is left; with holds left, it expires when the latest of them
     * does, whatever the attempt given up had extended it to, both in one atomic step. A confirmed reservation stays
     * confirmed; another owner's, or one without the attempt's hold, is left as it is.
     *
     * @return true when the attempt's hold was removed.
     */
    suspend fun abandon(
        scope: ReservationScope,
        digest: String,
        owner: AggregateRef,
        attempt: ReservationAttempt,
    ): Boolean

    /**
     * Confirms [owner]'s reservation of the key of [digest] for its fact committed at [version], making it permanent. Its holds of
     * attempts at [version] or before go (this fact's own, or attempts that never commit at a version it took); those
     * at later versions stay, so that a release by this or an earlier fact leaves the key to them. A pending
     * reservation of [owner] is confirmed even if it expired; a key held by no one, or only by another owner's expired
     * pending reservation, is taken confirmed, without holds: the fact committed, so it gets its key back. The
     * reservation keeps the greater of its version and [version], so confirming again, or a replay of an older fact,
     * changes nothing of its version. [version] is the fact's stream version, [UNVERSIONED] when there is none (a key imported
     * from 9.x).
     *
     * @return [ConfirmOutcome.Confirmed], or [ConfirmOutcome.Taken] when another owner's live reservation holds the key.
     */
    suspend fun confirm(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): ConfirmOutcome

    /**
     * Releases [owner]'s reservation of the key of [digest] for the owner's fact committed at [version] that gave the key up (a
     * rename). A key a later fact confirmed is kept: the release is an old fact's, replayed. Otherwise the
     * confirmation and the holds of attempts at [version] or before go, and the key is freed unless holds of attempts
     * at later versions are left: a later command of the owner reserved the key again and may commit with it, so the
     * reservation stays pending for them, a pending one keeping its expiry, a confirmed one expiring when the latest
     * of them does. [ANY_VERSION] frees the key
     * whichever fact confirmed it and whatever attempts hold it.
     *
     * @return true when [owner] held the key and gave its confirmation or a hold up.
     */
    suspend fun release(scope: ReservationScope, digest: String, owner: AggregateRef, version: Int): Boolean

    /** The live reservation of the key of [digest] in [scope]: confirmed, or pending and not expired. */
    suspend fun find(scope: ReservationScope, digest: String): Reservation?

    /**
     * What [scope] holds under [digest]: [ReservationLookup.Live] when a confirmed or unexpired pending reservation holds
     * it, [ReservationLookup.Expired] when an expired pending reservation still sits there (whose attempts may have
     * committed before anything confirmed it, #8490), or [ReservationLookup.Absent] when no reservation holds the key.
     */
    suspend fun lookup(scope: ReservationScope, digest: String): ReservationLookup

    companion object {
        /** The version of a confirmation no fact of the log made (a key imported from 9.x), and of a pending key. */
        const val UNVERSIONED: Int = 0

        /** The version of a release that frees the key whichever fact confirmed it (a migration's converge). */
        const val ANY_VERSION: Int = Int.MAX_VALUE
    }
}

/**
 * Where a reserved key is unique: the aggregate [type] of its owners (within the type, not the bounded
 * context), the [tenantId] (every unique key includes the tenant) and the [namespace], such as `user.name`.
 * A key unique across the type's tenants has the tenant [SYSTEM_TENANT], which no aggregate's tenant ever is. The
 * scope names the type, not only its owner, because some reads have no owner: [ReservationStore.find] looks a key up.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class ReservationScope @InternalWowApi constructor(
    val type: AggregateType,
    val tenantId: String,
    val namespace: String,
) {
    init {
        require(tenantId == SYSTEM_TENANT || tenantId.isNotBlank()) { "A reservation's tenant is not blank." }
        require(namespace.isNotBlank()) { "A reservation needs a namespace." }
    }

    /** Whether the keys of this scope are unique across tenants. */
    val isSystem: Boolean get() = tenantId == SYSTEM_TENANT

    /**
     * The digest [key] is known by in this scope, the only form of it Wow stores: the SHA-256, as 64 lower-case hex
     * digits, of the UTF-8 text `<context>.<aggregate>\n<tenant>\n<namespace>\n<key>`, the tenant empty
     * for a key unique across tenants. The scope is in it, so one address does not give one digest across tenants,
     * aggregate types or services; a store still keeps it beside its tenant and namespace, in its type's own storage.
     *
     * It names a key without telling it, but hides nothing from who can guess one: a digest is still about the person
     * the key names. Refuses, with an [IllegalArgumentException] that does not hold it, a key that is empty, or that is
     * no well-formed text (half of a surrogate pair), of which two could give one digest.
     */
    fun digestOf(key: String): String {
        require(key.isNotEmpty()) { "A reservation needs a key." }
        return requireNotNull(digestOrNull(key)) {
            "A reserved key is well-formed text, as its tenant and namespace are: half a character is in one of them."
        }
    }

    /** [digestOf] [key], or null when no aggregate can hold it: an empty key, or one that is no well-formed text. */
    @InternalWowApi
    fun digestOrNull(key: String): String? {
        if (key.isEmpty()) return null
        val text = "${type.context}.${type.name}\n$tenantId\n$namespace\n$key"
        val bytes = try {
            // A new encoder reports what `toByteArray` would write as `?`.
            Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text))
        } catch (_: CharacterCodingException) {
            return null
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").apply { update(bytes) }.digest())
    }

    /** This ReservationScope with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        type: AggregateType = this.type,
        tenantId: String = this.tenantId,
        namespace: String = this.namespace,
    ): ReservationScope = ReservationScope(type, tenantId, namespace)

    companion object {
        /**
         * The tenant of keys unique across the tenants of an aggregate type: empty, which no aggregate's tenant is (an
         * [AggregateRef]'s tenant is never blank), so it never meets a tenant's own keys.
         */
        const val SYSTEM_TENANT: String = ""

        /** The scope of [key] as [owner] reserves it: its type, and its tenant unless the key is a system one. */
        @JvmStatic
        fun of(owner: AggregateRef, key: ReservationKey): ReservationScope = ReservationScope(
            owner.type,
            if (key.system) SYSTEM_TENANT else owner.tenantId,
            key.namespace,
        )

        /** The scope of the keys an aggregate of [type] in [tenantId] reserves in [namespace] with [tenancy]. */
        @InternalWowApi
        @JvmStatic
        fun of(
            type: AggregateType,
            tenantId: String,
            namespace: String,
            tenancy: ReservationTenancy,
        ): ReservationScope =
            ReservationScope(type, if (tenancy == ReservationTenancy.SYSTEM) SYSTEM_TENANT else tenantId, namespace)

        /** A ReservationScope of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        fun of(type: AggregateType, tenantId: String, namespace: String): ReservationScope =
            ReservationScope(type, tenantId, namespace)
    }
}

/**
 * [owner]'s reservation of the key of [digest] in [scope]. A pending reservation expires at [expiresAt] (epoch
 * milliseconds), the latest expiry its holds were given but for those abandoned, and is held by the attempts in
 * [holds]; a confirmed one has no expiry, [version] is the version of the owner's fact that last confirmed it
 * ([ReservationStore.UNVERSIONED] for a pending one), and its [holds] are those of the owner's attempts that reserved
 * the key while it held it confirmed. Its owner is an aggregate of the scope's type.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class Reservation @InternalWowApi constructor(
    val scope: ReservationScope,
    val digest: String,
    val owner: AggregateRef,
    val expiresAt: Long?,
    val holds: List<ReservationHold> = emptyList(),
    val version: Int = ReservationStore.UNVERSIONED,
) {
    init {
        ReservationKey.requireDigest(digest)
        require(owner.type == scope.type) {
            "A key of ${scope.type} is reserved by an aggregate of that type, not $owner."
        }
        require(holds.distinctBy { it.attempt.id }.size == holds.size) { "A reservation holds each attempt once." }
        require(
            expiresAt == null || version == ReservationStore.UNVERSIONED
        ) { "A pending reservation has no version." }
    }

    /** Whether the reservation is permanent. */
    val confirmed: Boolean get() = expiresAt == null

    /** Whether the reservation still holds its key at [now] (epoch milliseconds). */
    fun isLive(now: Long): Boolean = expiresAt == null || now < expiresAt

    /**
     * The holds after [owner]'s attempt, holding by [hold], takes this expired reservation over
     * ([ReservationStore.takeOver]): [hold] alone for another owner; for this one's own owner, a renewal for the attempt
     * that committed, every hold kept, the attempt's in its place with [hold]'s expiry (or added last). Wow's stores'
     * own rule, left out of the ABI.
     */
    @InternalWowApi
    fun holdsTakenOverBy(owner: AggregateRef, hold: ReservationHold): List<ReservationHold> = when {
        owner != this.owner -> listOf(hold)
        holds.none { it.attempt.id == hold.attempt.id } -> holds + hold
        else -> holds.map { if (it.attempt.id == hold.attempt.id) hold else it }
    }

    /** This Reservation with the given fields replaced: Wow's own copy, left out of the ABI. */
    @InternalWowApi
    fun copyWith(
        scope: ReservationScope = this.scope,
        digest: String = this.digest,
        owner: AggregateRef = this.owner,
        expiresAt: Long? = this.expiresAt,
        holds: List<ReservationHold> = this.holds,
        version: Int = this.version,
    ): Reservation = Reservation(scope, digest, owner, expiresAt, holds, version)

    // The digest left out: a text goes further than the store, to a reader who may guess the key it is of (#8125).
    override fun toString(): String =
        "Reservation(scope=$scope, owner=$owner, expiresAt=$expiresAt, holds=$holds, version=$version)"

    companion object {
        /** A Reservation of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            scope: ReservationScope,
            digest: String,
            owner: AggregateRef,
            expiresAt: Long?,
            holds: List<ReservationHold> = emptyList(),
            version: Int = ReservationStore.UNVERSIONED,
        ): Reservation = Reservation(scope, digest, owner, expiresAt, holds, version)
    }
}

/**
 * How a [ReservationStore.reserve] ended.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch. The `else` reads a case as the key
 * not reserved, as Wow's callers do.
 */
@WowSpi
sealed interface ReserveOutcome {
    /**
     * The owner holds the key: [reservation], pending with the attempt's hold, or confirmed already.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class Reserved @InternalWowApi constructor(val reservation: Reservation) : ReserveOutcome {
        override fun equals(other: Any?): Boolean =
            this === other || other is Reserved && reservation == other.reservation

        override fun hashCode(): Int = reservation.hashCode()

        override fun toString(): String = "Reserved(reservation=$reservation)"

        companion object {
            /** A Reserved of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(reservation: Reservation): Reserved = Reserved(reservation)
        }
    }

    /**
     * Another owner's live reservation, [by], holds the key.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class Held @InternalWowApi constructor(val by: Reservation) : ReserveOutcome {
        override fun equals(other: Any?): Boolean = this === other || other is Held && by == other.by

        override fun hashCode(): Int = by.hashCode()

        override fun toString(): String = "Held(by=$by)"

        companion object {
            /** A Held of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(by: Reservation): Held = Held(by)
        }
    }

    /**
     * Another owner's pending reservation, [by], holds the key and has expired: left as it is, since its attempts
     * may have committed ([ReservationStore.takeOver]).
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    class Expired @InternalWowApi constructor(val by: Reservation) : ReserveOutcome {
        init {
            require(!by.confirmed) { "Only a pending reservation expires." }
        }

        override fun equals(other: Any?): Boolean = this === other || other is Expired && by == other.by

        override fun hashCode(): Int = by.hashCode()

        override fun toString(): String = "Expired(by=$by)"

        companion object {
            /** An Expired of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(by: Reservation): Expired = Expired(by)
        }
    }
}

/**
 * How a [ReservationStore.confirm] ended.
 *
 * Cases may be added in a minor release, so a `when` over it keeps an `else` branch. The `else` reads a case as not
 * [Taken], as Wow's callers do: the key is not known to be lost.
 */
@WowSpi
sealed interface ConfirmOutcome {
    /** The owner holds the key confirmed. */
    data object Confirmed : ConfirmOutcome

    /**
     * Another owner's live reservation, [by], holds the key: the fact committed without it.
     *
     * Fields may be added: construct one with [of]; the constructor is internal to Wow.
     */
    @Poko
    class Taken @InternalWowApi constructor(val by: Reservation) : ConfirmOutcome {
        companion object {
            /** A Taken of the given fields; parameters added later come last, with a default. */
            @JvmStatic
            fun of(by: Reservation): Taken = Taken(by)
        }
    }
}

/**
 * A reserved or released key, by the [digest] it has in its scope ([ReservationScope.digestOf]) and its [namespace],
 * without its owner or expiry: what a commit records. Its scope follows from the stream's aggregate
 * ([ReservationScope.of]): its type and its tenant, or no tenant when the key is a [system] one, unique across tenants.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class ReservationKey @InternalWowApi constructor(
    val namespace: String,
    val digest: String,
    val system: Boolean = false,
) {
    init {
        require(namespace.isNotBlank()) { "A reservation needs a namespace." }
        requireDigest(digest)
    }

    // The digest left out: a text goes further than the store, to a reader who may guess the key it is of (#8125).
    override fun toString(): String = "ReservationKey(namespace=$namespace, system=$system)"

    companion object {
        private const val DIGEST_LENGTH = 64

        /** A ReservationKey of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(namespace: String, digest: String, system: Boolean = false): ReservationKey =
            ReservationKey(namespace, digest, system)

        /**
         * Refuses a [digest] that is not 64 lower-case hex digits, so that a key itself, passed by mistake, never
         * reaches a store; the message does not hold it.
         */
        @JvmStatic
        fun requireDigest(digest: String) {
            require(digest.length == DIGEST_LENGTH && digest.all { it in '0'..'9' || it in 'a'..'f' }) {
                "A reserved key is named by its digest, 64 lower-case hex digits (ReservationScope.digestOf), never by " +
                    "its text."
            }
        }
    }
}
