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

package me.ahoo.wow.kernel

import me.ahoo.wow.api.annotation.InternalWowApi

/**
 * How an event type is named in the log and which schema revision the model reads it as.
 *
 * Records of an older revision are read through its upgrades: the one from revision `n` turns a revision `n` payload
 * into a revision `n + 1` one, so every revision from 1 up to [revision] needs one. [aliases] are names
 * the type had before, so renaming it keeps its history readable. Two event types are equal when they name, revise and
 * read the same way and upgrade from the same revisions; the upgrades themselves are functions, compared by none.
 */
class EventType @InternalWowApi constructor(
    val name: String,
    val revision: Int,
    val type: Class<*>,
    @property:InternalWowApi
    val upgrades: Map<Int, EventUpgrade> = emptyMap(),
    val aliases: Set<String> = emptySet(),
) {
    init {
        require(revision >= 1) { "An event revision starts at 1." }
        val missing = (1 until revision) - upgrades.keys
        require(missing.isEmpty()) { "$name revision $revision lacks upgrades from revisions $missing." }
        require(upgrades.keys.all { it in 1 until revision }) { "$name has an upgrade beyond its revision." }
    }

    override fun equals(other: Any?): Boolean =
        this === other || other is EventType && valueFields() == other.valueFields()

    override fun hashCode(): Int = valueFields().hashCode()

    override fun toString(): String =
        "EventType(name=$name, revision=$revision, type=${type.name}, upgrades=${upgrades.keys}, aliases=$aliases)"

    private fun valueFields(): List<Any?> = listOf(name, revision, type, upgrades.keys, aliases)
}
