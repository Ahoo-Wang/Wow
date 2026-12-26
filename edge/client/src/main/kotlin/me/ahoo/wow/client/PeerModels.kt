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

package me.ahoo.wow.client

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.decide.requireUse
import me.ahoo.wow.api.read.StateView
import me.ahoo.wow.manifest.Manifest
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * The aggregate types of the peers by their state classes, and the classes of their events: a [StateView] names its
 * aggregate, the view a peer's api generates; the contracts on the class path name each aggregate's state schema
 * (`#/$defs/<key>`), whose class (`x-wow-class`) a caller queries the snapshots of, and each event's schema, whose
 * class (`x-wow-class`) an event body is decoded as when [classLoader] has it. An aggregate's events are known
 * by the names a node answers them under ([EventManifest.namesIn][me.ahoo.wow.manifest.EventManifest.namesIn]):
 * `context.aggregate.<name>`, for its name and each former one, as a published stream's consumer knows them.
 */
internal class PeerModels(
    private val types: Map<String, List<AggregateType>>,
    private val events: Map<AggregateType, Map<String, Declared>> = emptyMap(),
    private val classLoader: () -> ClassLoader? = { Thread.currentThread().contextClassLoader },
) {
    private val eventClasses = ConcurrentHashMap<String, Optional<Class<*>>>()

    /**
     * The aggregate type whose state is of [stateType], or that the [StateView] [stateType] names.
     *
     * @throws IllegalArgumentException when no contract, or several, have an aggregate of that state.
     */
    fun typeOf(stateType: Class<*>): AggregateType {
        StateView.typeOf(stateType)?.let { return it }
        val found = types[stateType.name].orEmpty()
        requireUse(found.isNotEmpty()) { "No contract has an aggregate whose state is ${stateType.name}." }
        requireUse(found.size == 1) { "The aggregates $found share the state ${stateType.name}: query them by type." }
        return found.single()
    }

    /** An event as a contract declares it: the [className] its body is read into, at its [revision]. */
    class Declared(val className: String, val revision: Int)

    /**
     * The class of [type]'s event [name] at [revision], as a node answers it (`context.aggregate.<name>`, or a former
     * name), that the contract names at that revision, or null when it names none, declares another revision (a body
     * of another shape, which stays a tree, as a published stream's consumer keeps it), or the class path lacks it.
     */
    fun eventClassOf(type: AggregateType, name: String, revision: Int): Class<*>? {
        val className = events[type]?.get(name)?.takeIf { it.revision == revision }?.className ?: return null
        return eventClasses.computeIfAbsent(className) {
            Optional.ofNullable(
                try {
                    Class.forName(className, false, classLoader() ?: PeerModels::class.java.classLoader)
                } catch (_: ClassNotFoundException) {
                    null
                },
            )
        }.orElse(null)
    }

    companion object {
        /** The aggregates of every context in [manifests], by their state `x-wow-class`, and the classes of their events. */
        fun of(manifests: List<Manifest>): PeerModels = PeerModels(
            manifests.flatMap { manifest ->
                manifest.contexts.flatMap { context ->
                    context.aggregates.mapNotNull { aggregate ->
                        manifest.schemas.classNameAt(aggregate.state.schema)?.let { binary ->
                            binary to AggregateType(context.name, aggregate.name)
                        }
                    }
                }
            }.groupBy({ it.first }, { it.second }).mapValues { (_, types) -> types.distinct() },
            manifests.flatMap { manifest ->
                manifest.contexts.flatMap { context ->
                    context.aggregates.map { aggregate ->
                        AggregateType(context.name, aggregate.name) to aggregate.events
                            .flatMap { event ->
                                val className = manifest.schemas.classNameAt(event.schema)
                                    ?: return@flatMap emptyList()
                                val declared = Declared(className, event.revision)
                                event.namesIn(context.name, aggregate.name).map { it to declared }
                            }.toMap()
                    }
                }
            }.toMap(),
        )
    }
}
