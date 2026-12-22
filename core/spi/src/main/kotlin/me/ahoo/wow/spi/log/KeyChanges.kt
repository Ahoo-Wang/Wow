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
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.Poko
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationKey

/**
 * The keys a commit [reserved], held already or not, and those it [released], each in the order its decision did: a
 * part of its fact ([EventStreamRecord.keyChanges]), since what they decide outlives every delivery. Whether an
 * expired reservation's attempt committed with the key is read from them, and so are the confirmations and releases
 * the `reservation` subscription makes when the kernel's own never ran: the keys reserved first, then the keys
 * released, so a release is not lost to a crash after the append.
 *
 * A commit that changed no key has none at all, not an empty one. A backend stores them as the text
 * [KeyChangesCodec] writes, never reading into it.
 *
 * Fields may be added: construct one with [of]; the constructor is internal to Wow.
 */
@WowSpi
@Poko
class KeyChanges @InternalWowApi constructor(
    val reserved: List<ReservationKey> = emptyList(),
    val released: List<ReservationKey> = emptyList(),
) {
    init {
        require(reserved.isNotEmpty() || released.isNotEmpty()) { "A commit that changed no key has no key changes." }
    }

    companion object {
        /** The KeyChanges of the given fields; parameters added later come last, with a default. */
        @JvmStatic
        @JvmOverloads
        fun of(
            reserved: List<ReservationKey> = emptyList(),
            released: List<ReservationKey> = emptyList(),
        ): KeyChanges = KeyChanges(reserved, released)
    }
}

/**
 * The one text of a commit's [KeyChanges], which every log stores beside the stream's other facts:
 * `{"reserved":[{"namespace","digest","system"}],"released":[…]}`, a list without keys and a key's `system` when false
 * left out. A key is in it by its digest alone ([me.ahoo.wow.spi.reservation.ReservationScope.digestOf]): the log is
 * never erased. A reader ignores the members it does not know, so a later minor version may add one.
 */
@WowSpi
object KeyChangesCodec {
    /** [changes] as the text a log stores; a commit without any stores none. */
    fun encode(changes: KeyChanges): String =
        WowJson.mapper.writeValueAsString(ChangesWire(changes.reserved.map(::wireOf), changes.released.map(::wireOf)))

    /** The key changes [text] holds; null when it names no key this version knows of. */
    fun decode(text: String): KeyChanges? {
        val wire = WowJson.mapper.readValue(text, ChangesWire::class.java)
        if (wire.reserved.isEmpty() && wire.released.isEmpty()) return null
        return KeyChanges(wire.reserved.map(::keyOf), wire.released.map(::keyOf))
    }

    private fun wireOf(key: ReservationKey) = KeyWire(key.namespace, key.digest, key.system)

    private fun keyOf(wire: KeyWire) = ReservationKey(wire.namespace, wire.digest, wire.system)

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private class ChangesWire(
        val reserved: List<KeyWire> = emptyList(),
        val released: List<KeyWire> = emptyList(),
    )

    private class KeyWire(
        val namespace: String,
        val digest: String,
        @field:JsonInclude(JsonInclude.Include.NON_DEFAULT) val system: Boolean = false,
    )
}
