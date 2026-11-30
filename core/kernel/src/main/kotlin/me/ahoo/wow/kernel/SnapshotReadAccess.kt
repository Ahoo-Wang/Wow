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

import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import java.util.concurrent.ConcurrentHashMap

private val logger = KotlinLogging.logger {}

/** The aggregate types a snapshot of which held a value its state class does not read back, each warned of once. */
private val unreadStates: MutableSet<AggregateType> = ConcurrentHashMap.newKeySet()

/**
 * The declared access attributes a state read of [snapshot] is admitted on, in their stored form (#7471): those its
 * state derives now under [model], as a command's state does, the state read from [tree], the snapshot's state as the
 * read parsed it. Null where the read is admitted on the attributes the snapshot stored instead, as its snapshot
 * queries are:
 *
 * - A snapshot of another state revision. A newer one, which a node of an earlier release reads during a rolling
 *   upgrade, was written with its attributes by the newer model; an older one keeps its own until the revision's
 *   rebuild rewrites it (a parked one until its entry is retried).
 * - A state that does not read as [model]'s with every value it stores kept ([admitted]), warned of once per type.
 *
 * Only a state read asks it. It gives the attributes, never the state, which it reads more leniently than the kernel
 * reads a snapshot to source a command ([fitting]).
 */
@InternalWowApi
fun <S : Any> EventCodec.readAccessOf(
    model: AggregateModel<S>,
    snapshot: SnapshotRecord,
    tree: JsonNode,
): Map<String, Any?>? {
    if (snapshot.stateRevision != model.stateRevision) {
        return null
    }
    return admitted(model, snapshot, tree)?.let { accessOf(model, it) }
}

/**
 * [tree], the state of [snapshot], a snapshot at [model]'s state revision, read as [model]'s state for a read's
 * admission alone; null when it does not bind, or the state bound does not write back every value [tree] holds.
 *
 * It is lenient where the kernel is not ([fitting]): it takes a snapshot of any schema fingerprint, and a property the
 * state class has and the snapshot lacks reads as the class's default. The state revision's contract makes that sound
 * for the attributes a read is admitted on: within one revision a stored snapshot still reads as the state, since an
 * optional property added needs no new revision, and every value it stores is kept or the read is not admitted on it.
 * A command's state is never sourced so: deciding on a state with a property defaulted rather than replayed could
 * decide differently from the log, which is why it stays private to this file.
 */
private fun <S : Any> EventCodec.admitted(model: AggregateModel<S>, snapshot: SnapshotRecord, tree: JsonNode): S? {
    val state = try {
        decodeTree(tree, model.stateType)
    } catch (_: JacksonException) {
        null
    }
    if (state != null && keeps(stateTree(state), tree)) {
        return state
    }
    if (unreadStates.add(model.type)) {
        logger.warn {
            "The snapshot of ${snapshot.ref} holds a value ${model.stateType.name} does not read back: a property a " +
                "newer release added, or a field removed or retyped without a new state revision. State reads of " +
                "such snapshots of ${model.type} are admitted on the access attributes they stored until each " +
                "aggregate's next commit or a rebuild of its snapshot."
        }
    }
    return null
}

/**
 * Whether [written], the value a bound state writes back where [stored] was, keeps every value of it: each property of
 * an object, each element of an array, each scalar as the same JSON value ([EventCodec.sameJson]). A stored null may
 * be left out, and a property [written] has beyond them is one its class added.
 */
private fun EventCodec.keeps(written: JsonNode?, stored: JsonNode): Boolean = when {
    written == null -> stored.isNull
    stored.isObject -> stored.properties().all { (name, value) -> keeps(written.get(name), value) }
    stored.isArray -> written.size() == stored.size() && stored.indices().all { keeps(written.get(it), stored.get(it)) }
    else -> sameJson(written, stored)
}

private fun JsonNode.indices(): IntRange = 0 until size()
