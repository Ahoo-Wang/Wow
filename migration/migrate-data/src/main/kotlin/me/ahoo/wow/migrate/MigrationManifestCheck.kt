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

package me.ahoo.wow.migrate

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.accessAttributeTypeOf

/**
 * Whether the V10 Manifest and V10 aggregate models the migration tool holds agree on every aggregate present in both.
 *
 * The tool scopes imported streams and compares 9.x snapshots by the Manifest's ownership, id source and access
 * attributes ([AggregatePlan], [StreamConverter], [StateComparison]), while it decodes events, rebuilds states and
 * stamps streams by the models ([DecodeCheck], [SnapshotWriter], [StateComparison]). A Manifest that disagrees with a
 * model would silently import streams under one ownership or id source and stamp or compare them under another.
 *
 * Unlike a service node's start check (`ManifestCheck`), aggregates absent from either side are left out by design:
 * the tool's Manifest may lack an aggregate a partial plan imports ([AggregatePlan.manifest]), and a configured
 * classpath may hold extra modules whose Manifests were not passed. Commands and lifecycle handlers are not compared
 * either, since the tool runs no decide function ([MigrationModels]).
 */
internal object MigrationManifestCheck {
    /** Every disagreement between [manifest] and [models] on aggregates present in both. */
    fun differences(manifest: Manifest, models: MigrationModels): List<String> = buildList {
        manifest.contexts.forEach { context ->
            context.aggregates.forEach { aggregate ->
                val type = AggregateType(context.name, aggregate.name)
                models.find(type)?.let { addAll(differences(type, aggregate, it)) }
            }
        }
    }

    /** Every disagreement between [aggregate] and [model] of [type]. */
    fun differences(type: AggregateType, aggregate: AggregateManifest, model: AggregateModel<*>): List<String> =
        buildList {
            addAll(aggregateDifferences(type, aggregate, model))
            addAll(eventDifferences(type, aggregate, model))
        }

    /** Fails with [MigrationException] listing every disagreement between [manifest] and [models]. */
    fun requireAligned(manifest: Manifest, models: MigrationModels) {
        val diffs = differences(manifest, models)
        if (diffs.isNotEmpty()) {
            throw mismatch(diffs)
        }
    }

    /** Fails with [MigrationException] listing every disagreement between [aggregate] and [model] of [type]. */
    fun requireAligned(type: AggregateType, aggregate: AggregateManifest?, model: AggregateModel<*>) {
        if (aggregate == null) return
        val diffs = differences(type, aggregate, model)
        if (diffs.isNotEmpty()) {
            throw mismatch(diffs)
        }
    }

    private fun mismatch(differences: List<String>): MigrationException = MigrationException(
        "The Manifest and the V10 aggregate models disagree:\n" + differences.joinToString("\n") { "- $it" },
    )

    private fun aggregateDifferences(
        type: AggregateType,
        aggregate: AggregateManifest,
        model: AggregateModel<*>,
    ): List<String> = buildList {
        if (aggregate.ownership != model.ownership) {
            add(
                "aggregate $type is of ownership ${aggregate.ownership} in the Manifest, ${model.ownership} " +
                    "in the model",
            )
        }
        if (aggregate.idSource != model.idSource) {
            add(
                "aggregate $type takes its id from ${aggregate.idSource} in the Manifest, ${model.idSource} " +
                    "in the model",
            )
        }
        addAll(accessDifferences(type, aggregate, model))
        val retired = aggregate.retired.mapTo(LinkedHashSet()) { fullName(type, it) }
        (retired - model.retiredEvents).forEach {
            add("event $it is retired in the Manifest but not by the model of $type")
        }
        (model.retiredEvents - retired).forEach {
            add("event $it is retired by the model of $type but not in the Manifest")
        }
    }

    private fun accessDifferences(
        type: AggregateType,
        aggregate: AggregateManifest,
        model: AggregateModel<*>,
    ): List<String> = buildList {
        val listed = LinkedHashMap<String, AccessAttributeManifest>()
        val seenLower = HashSet<String>()
        aggregate.access.forEach { attribute ->
            if (!seenLower.add(attribute.name.lowercase())) {
                add("access attribute ${attribute.name} of $type is listed more than once in the Manifest")
            } else {
                listed[attribute.name] = attribute
            }
        }
        val declared = model.accessAttributes.associateBy { it.name }
        (listed.keys - declared.keys).forEach {
            add("access attribute $it of $type is in the Manifest but the model does not declare it")
        }
        (declared.keys - listed.keys).forEach {
            add("access attribute $it of $type is declared by the model but not in the Manifest")
        }
        listed.values.forEach { attribute ->
            val modelled = declared[attribute.name] ?: return@forEach
            val held = accessAttributeTypeOf(modelled.type)
            if (attribute.type != held || attribute.multiple != modelled.multiple) {
                add(
                    "access attribute ${attribute.name} of $type holds " +
                        "${values(attribute.type, attribute.multiple)} in the Manifest, " +
                        "${values(held, modelled.multiple)} in the model",
                )
            }
        }
    }

    private fun eventDifferences(
        type: AggregateType,
        aggregate: AggregateManifest,
        model: AggregateModel<*>,
    ): List<String> = buildList {
        val listed = HashSet<Class<*>>()
        aggregate.events.forEach { event ->
            val name = fullName(type, event.name)
            val eventType = model.findEventType(name)
            if (eventType == null || eventType.name != name) {
                add("event $name is in the Manifest but the model of $type does not name it so")
                return@forEach
            }
            listed += eventType.type
            if (eventType.revision != event.revision) {
                add("event $name is of revision ${event.revision} in the Manifest, ${eventType.revision} in the model")
            }
            val aliases = event.aliases.map { fullName(type, it) }
            aliases.filter { model.findEventType(it) != eventType }.forEach {
                add("event $name has the former name $it in the Manifest but not in the model of $type")
            }
            (eventType.aliases - aliases.toSet()).forEach {
                add("event $name has the former name $it in the model of $type but not in the Manifest")
            }
        }
        model.knownEventNames.mapNotNullTo(LinkedHashSet(), model::findEventType)
            .filter { it.type !in SYSTEM_EVENTS && it.type !in listed }
            .forEach { add("event ${it.name} is named by the model of $type but not in the Manifest") }
    }

    private fun values(type: AccessAttributeManifest.Type, multiple: Boolean): String =
        if (multiple) "several $type values" else "one $type value"

    private fun fullName(type: AggregateType, name: String): String = if ('.' in name) name else "$type.$name"

    private val SYSTEM_EVENTS: Set<Class<*>> = (Lifecycle.EVENTS.values + Schedules.EVENTS.values).toSet()
}
