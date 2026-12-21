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

import tools.jackson.databind.JsonNode

/**
 * The upgrades an event class of another context's api carries on itself (its `@Upgrade` functions, which travel with
 * the class), as a handler that takes the class reads them: [type] at [revision], and the upgrade from each revision it
 * has one from. A published record of the event at an earlier revision, from [floor] on, is upgraded to [revision]
 * and read as the class; one below [floor] is not.
 *
 * [floor] is the start of the longest run of upgrades that ends at [revision]: a chain whose upgrade from 1 stayed in
 * the producer's domain module reads from the revision after the gap. With no upgrade, [floor] is [revision].
 */
class PeerUpgrades(
    val type: Class<*>,
    val revision: Int,
    upgrades: Map<Int, EventUpgrade>,
) {
    /** The upgrade from each revision, the one from `n` turning a revision `n` payload into a revision `n + 1` one. */
    val upgrades: Map<Int, EventUpgrade> = upgrades.toMap()

    init {
        require(revision >= 1) { "An event revision starts at 1." }
        require(this.upgrades.keys.all { it in 1 until revision }) {
            "${type.name} at revision $revision has an upgrade from ${this.upgrades.keys.filter { it !in 1 until revision }}."
        }
    }

    /** The earliest revision a record of [type] is read from. */
    val floor: Int = generateSequence(revision) { (it - 1).takeIf { from -> from in this.upgrades } }.last()

    /**
     * Whether a record of [type] at revision [found], under a contract that declares it at [declared], is read through
     * these upgrades: the chain ends at the contract's revision, and [found] is below it and not below [floor].
     */
    fun reads(found: Int, declared: Int): Boolean = declared == revision && found in floor until revision

    /**
     * [payload], a record at revision [found], upgraded to [revision], one revision at a time; [payload] itself is not
     * changed, since a record is read by every subscription and again on each retry, and an upgrade may change the
     * tree it is given. An upgrade that throws fails as a [PeerUpgradeException], naming the revision and the class,
     * not the values.
     */
    fun upgrade(payload: JsonNode, found: Int): JsonNode {
        var upgraded = payload.deepCopy()
        for (from in found until revision) {
            upgraded = try {
                upgrades.getValue(from).upgrade(upgraded)
            } catch (
                // An upgrade is the producer's code: whatever it throws fails the read, without its message.
                @Suppress("TooGenericExceptionCaught") failure: Exception,
            ) {
                throw PeerUpgradeException(type, from, failure.javaClass.name)
            }
        }
        return upgraded
    }

    override fun toString(): String = "PeerUpgrades(${type.name}, revision=$revision, from=${upgrades.keys.sorted()})"
}

/**
 * The upgrade of [type] from revision [from] threw [thrown] while a handler read a published record of it: the record
 * is not read, and its handling fails as any handler's does. Its message names the class and the revision, and the
 * class of what was thrown, but not its message, which may hold the record's values.
 */
class PeerUpgradeException(val type: Class<*>, val from: Int, val thrown: String) :
    IllegalStateException(
        "The upgrade of ${type.name} from revision $from, which travels with the class, threw $thrown: its records of " +
            "revision $from and earlier are not read until the class carries an upgrade that reads them.",
    )
