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

package me.ahoo.wow.runtime.admission

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.naming.NameRules
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.spi.store.StorageNames

/**
 * The aggregate models a node serves, found by their [AggregateType] (step 1).
 *
 * Refuses two models of the same [AggregateType] and, within one context, two models whose aggregate names fold to
 * one storage part ([NameRules.storageClashes]), so they never share tables, collections or indices. For the same
 * reason it refuses two models, of any contexts, that resolve to one final storage name ([StorageNames.of]): two
 * contexts can fold to one part, and two shortened names can end in one hash.
 */
@InternalWowApi
class ModelRegistry(models: Collection<AggregateModel<*>>) {
    private val byType: Map<AggregateType, AggregateModel<*>> = models.associateBy { it.type }

    init {
        require(byType.size == models.size) { "Two models share an aggregate type." }
        models.groupBy { it.type.context }.forEach { (context, contextModels) ->
            NameRules.storageClashes(contextModels.map { it.type.name }).firstOrNull()?.let { (name, other) ->
                throw IllegalArgumentException(
                    "The aggregate $context.$name ${NameRules.storageClashProblem(name, "$context.$other")}.",
                )
            }
        }
        refuseSharedStorage(byType.keys)
    }

    /** The models, one per aggregate type. */
    val models: Collection<AggregateModel<*>> get() = byType.values

    /** The contexts of the models. */
    val contexts: Set<String> = byType.keys.mapTo(LinkedHashSet()) { it.context }

    /** The model of [type], or null when this node serves none. */
    fun find(type: AggregateType): AggregateModel<*>? = byType[type]

    /** Refuses two of [types] with one storage name of any kind, whichever of the kinds this node's stores keep. */
    private fun refuseSharedStorage(types: Set<AggregateType>) {
        val holders = HashMap<String, AggregateType>()
        fun take(name: String, type: AggregateType) {
            val holder = holders.putIfAbsent(name, type)
            require(holder == null) {
                "The aggregate $type takes the storage name \"$name\" of the aggregate $holder: the two would share " +
                    "that table, collection or index; rename one of the aggregates or of their contexts."
            }
        }
        StorageNames.AGGREGATE_KINDS.forEach { kind ->
            types.forEach { take(StorageNames.of(kind, it.context, it.name), it) }
        }
        StorageNames.CONTEXT_KINDS.forEach { kind ->
            types.distinctBy { it.context }.forEach { take(StorageNames.of(kind, it.context), it) }
        }
    }
}
