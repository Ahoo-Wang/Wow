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

/**
 * Where a reserved key is unique: the aggregate [type] of its owners (within the type, not the bounded
 * context), the [tenantId] (every unique key includes the tenant) and the [namespace], such as `user.name`.
 * A key unique across the type's tenants has the tenant [SYSTEM_TENANT], which no aggregate's tenant ever is. The
 * scope names the type, not only its owner, because some reads have no owner: a key is looked up by its scope alone.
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
