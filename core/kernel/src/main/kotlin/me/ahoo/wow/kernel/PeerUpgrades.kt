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
@InternalWowApi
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
     * [payload], a record of the event [name] at revision [found], upgraded to [revision], one revision at a time;
     * [payload] itself is not changed, since a record is read by every subscription and again on each retry, and an
     * upgrade may change the tree it is given. An upgrade that throws, or that does not link (an api jar whose
     * function went), fails as a [PeerUpgradeException], naming the event, the revision and the class, not the values.
     */
    fun upgrade(payload: JsonNode, found: Int, name: String = type.name): JsonNode {
        var upgraded = payload.deepCopy()
        for (from in found until revision) {
            upgraded = step(from, upgraded, name)
        }
        return upgraded
    }

    /**
     * The upgrade from [from] run on [payload]. An upgrade is the producer's code: whatever it throws fails the read,
     * its message kept out, a stack it overflows included. Only the JVM's own failures (out of memory, an internal
     * error) are the node's, and go on.
     */
    private fun step(from: Int, payload: JsonNode, name: String): JsonNode = try {
        upgrades.getValue(from).upgrade(payload)
    } catch (failure: StackOverflowError) {
        failed(name, from, failure)
    } catch (failure: VirtualMachineError) {
        throw failure
    } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
        failed(name, from, failure)
    }

    private fun failed(name: String, from: Int, failure: Throwable): Nothing =
        throw PeerUpgradeException(name, type, from, failure)

    override fun toString(): String = "PeerUpgrades(${type.name}, revision=$revision, from=${upgrades.keys.sorted()})"
}

/**
 * The upgrade of [type] from revision [from] threw [cause] while a handler read a published record of the event [name]
 * (#7644): the record is not read, and the handling fails, and parks the aggregate, as any handler's does. It is the
 * aggregate's own failure, so however many aggregates hit it, the partition does not pause for it. Its message and its
 * description name the event, the revision and the class; the cause stays for the log, its message never in the
 * reason, since it may hold the record's values.
 */
@InternalWowApi
class PeerUpgradeException(val name: String, val type: Class<*>, val from: Int, cause: Throwable) :
    IllegalStateException(
        "The upgrade of $name from revision $from, which ${type.name} carries, threw ${cause.javaClass.name}: its " +
            "records of revision $from and earlier are not read until the producer's api carries an upgrade that " +
            "does not throw, and the consumer takes it.",
        cause,
    ),
    AggregateOwnFailure
