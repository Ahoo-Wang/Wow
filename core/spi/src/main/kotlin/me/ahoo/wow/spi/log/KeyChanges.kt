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

package me.ahoo.wow.spi.log

import com.fasterxml.jackson.annotation.JsonInclude
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationKey
import java.util.Collections

/**
 * The keys a commit [reserved], held already or not, by which [hold], and those it [released], each in the order its
 * decision did: a part of its fact ([EventStreamRecord.keyChanges]), since what they decide outlives every delivery.
 * Whether the attempt of a hold committed with the key is read from them, and so is what the `reservation` subscription
 * does: it confirms the keys reserved, then releases the keys released, so neither is lost to a crash after the append.
 *
 * It is one [text], which a log stores beside the stream's other facts and gives back as it is ([ofText]), never
 * reading into it. So a member a later version adds survives a log that does not know it, and a text this version
 * cannot read stops no read of the log: it fails only who asks for the keys. The `reservation` subscription then parks
 * that aggregate alone, and a key whose hold it is about is not given away. So it is with keys reserved by no named
 * hold, as release candidates of Wow 10 wrote them.
 *
 * A commit that changed no key has none at all, not an empty one.
 */
@WowSpi
class KeyChanges private constructor(
    /**
     * `{"hold":"…","reserved":[{"namespace","digest","system"}],"released":[…]}`, a list without keys, the hold without
     * keys reserved, and a key's `system` when false left out. A key is in it by its digest alone
     * ([me.ahoo.wow.spi.reservation.ReservationScope.digestOf]): the log is never erased.
     */
    val text: String,
    keys: Lazy<Keys>,
) {
    private val keys: Keys by keys

    /**
     * The id of the hold the decision reserved its keys by, null when it reserved none: in a key's row, this very
     * hold is the commit's. Fails when this version cannot read [text].
     */
    val hold: String? get() = keys.hold

    /** The keys the decision reserved. Fails when this version cannot read [text]. */
    val reserved: List<ReservationKey> get() = keys.reserved

    /** The keys the decision released. Fails when this version cannot read [text]. */
    val released: List<ReservationKey> get() = keys.released

    override fun equals(other: Any?): Boolean = this === other || other is KeyChanges && text == other.text

    override fun hashCode(): Int = text.hashCode()

    // The text names the keys by their digests, which a text in a log or a message does not show: its size alone (#8125).
    override fun toString(): String = "KeyChanges(${text.length} characters)"

    private class Keys(val hold: String?, val reserved: List<ReservationKey>, val released: List<ReservationKey>) {
        init {
            require(hold?.isNotBlank() ?: reserved.isEmpty()) { "A commit names the hold it reserved its keys by." }
        }
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private class KeysWire(
        val hold: String? = null,
        val reserved: List<KeyWire> = emptyList(),
        val released: List<KeyWire> = emptyList(),
    )

    private class KeyWire(
        val namespace: String,
        val digest: String,
        @field:JsonInclude(JsonInclude.Include.NON_DEFAULT) val system: Boolean = false,
    )

    companion object {
        /**
         * The KeyChanges of the given keys, one at least, those [reserved] by [hold], which is there exactly when any
         * is; parameters added later come last, with a default. The lists are copied: one changed afterwards changes no
         * KeyChanges, whose keys stay those of its [text].
         */
        @JvmStatic
        @JvmOverloads
        fun of(
            reserved: List<ReservationKey> = emptyList(),
            released: List<ReservationKey> = emptyList(),
            hold: String? = null,
        ): KeyChanges {
            val reservedKeys = unmodifiable(reserved)
            val releasedKeys = unmodifiable(released)
            require(reservedKeys.isNotEmpty() || releasedKeys.isNotEmpty()) {
                "A commit that changed no key has no key changes."
            }
            require(reservedKeys.isNotEmpty() || hold == null) { "A commit that reserved no key has no hold." }
            val keys = Keys(hold, reservedKeys, releasedKeys)
            val wire = KeysWire(hold, reservedKeys.map(::wireOf), releasedKeys.map(::wireOf))
            return KeyChanges(WowJson.mapper.writeValueAsString(wire), lazyOf(keys))
        }

        /** The KeyChanges a log stored as [text], unread: what a log's read gives a stream. */
        @JvmStatic
        fun ofText(text: String): KeyChanges = KeyChanges(text, lazy(LazyThreadSafetyMode.PUBLICATION) { keysOf(text) })

        /** The keys in [text]; a member this version does not know is passed over, so a later one may add one. */
        private fun keysOf(text: String): Keys {
            val wire = WowJson.mapper.readValue(text, KeysWire::class.java)
            val reserved = unmodifiable(wire.reserved.map(::keyOf))
            val released = unmodifiable(wire.released.map(::keyOf))
            return Keys(wire.hold, reserved, released)
        }

        /** A copy of [keys] that neither its caller's list nor a cast to a mutable one changes. */
        private fun unmodifiable(keys: List<ReservationKey>): List<ReservationKey> =
            if (keys.isEmpty()) emptyList() else Collections.unmodifiableList(keys.toList())

        private fun wireOf(key: ReservationKey) = KeyWire(key.namespace, key.digest, key.system)

        private fun keyOf(wire: KeyWire) = ReservationKey(wire.namespace, wire.digest, wire.system)
    }
}
