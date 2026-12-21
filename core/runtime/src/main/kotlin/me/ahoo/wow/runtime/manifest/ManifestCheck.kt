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

package me.ahoo.wow.runtime.manifest

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalCommand
import me.ahoo.wow.api.lifecycle.Lifecycle
import me.ahoo.wow.api.schedule.Schedules
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.accessAttributeTypeOf
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson

/**
 * Whether a service's Manifest and the aggregate models it runs say the same: every edge projects
 * the Manifest (routes, OpenAPI, clients), so a node whose models disagree with it would serve a contract it does not
 * keep. A node checks it when it is assembled and refuses to start on any difference:
 *
 * - an aggregate type in the Manifest without a model, or a model of an aggregate type the Manifest does not list;
 * - a different [ownership][AggregateManifest.ownership] or [id source][AggregateManifest.idSource]: the read side
 *   scopes a caller's reads by the Manifest's, admission its commands by the model's, so a Manifest that said
 *   `TENANT` where the model says `OWNER` would let an owner read every owner's aggregate it may not change;
 * - an access attribute ([AggregateManifest.access]) the model does not declare, or one it declares that the Manifest
 *   does not list, or one whose values are of another type or another multiplicity: the read side compiles an access
 *   policy over the Manifest's, the kernel over the model's;
 * - a retired event ([AggregateManifest.retired]) the model does not retire, or one it retires that the Manifest does
 *   not list;
 * - a command of the Manifest the model does not decide under that name, or a command the model decides
 *   ([AggregateModel.commandTypes]) that the Manifest does not list; the lifecycle commands are compared apart, and the
 *   schedule system commands every model decides (`wow.schedule.SetSchedule`, `CancelSchedule`) are not listed;
 * - a former name ([me.ahoo.wow.manifest.CommandManifest.aliases]) the model does not read as that command, or one the
 *   model reads as the command and the Manifest does not list, a mounted command's as a decided one's;
 * - a different [creation][me.ahoo.wow.api.aggregate.Creation];
 * - a command the Manifest lists as [internal][CommandManifest.internal] whose class is not `@InternalCommand`, or one
 *   whose class is and the Manifest does not: the public port serves a command by the Manifest's mark, the intake
 *   refuses a relayed caller's request for one by its class's; a system command marked internal is refused too;
 * - a command the Manifest names an [id property][CommandManifest.idProperty] of that the model does not read its
 *   aggregate's id from ([AggregateModel.idFromBody]), or one it reads it from that names none in the Manifest, or
 *   whose name differs from the model's ([AggregateModel.idPropertyOf]) or does not exist on the command class when
 *   the model did not name the property;
 * - a mounted command of the Manifest the model does not mount under that name, or one the model mounts
 *   ([AggregateModel.mountedCommandTypes]) that the Manifest does not list as mounted;
 * - an event of the Manifest the model does not name so, or of another revision, a former name
 *   ([me.ahoo.wow.manifest.EventManifest.aliases]) the model does not read as that event, or one it reads as the
 *   event that the Manifest does not list, and an event the model names that the Manifest does not list (the lifecycle
 *   and schedule events every model knows are not listed);
 * - a different set of lifecycle commands.
 *
 * Not compared here: the schemas of the state, the events and the commands, and their definitions, which the masks, the
 * query schemas and the sink's catalog read from the Manifest while the kernel writes by the classes. The build
 * generates them from the classes, and the start compiles the read side's view of them ([ManifestLoader]). Nor what
 * the node reads from one side alone: whether the aggregate keeps snapshots, the Manifest's (the model carries none);
 * the revision of its state, the events a function produces and a command's `@OccurredAt` property, the model's (the
 * Manifest's are the compatibility gate's, when the service is built).
 */
internal object ManifestCheck {
    /** Every difference between [manifest] and [models]; empty when they agree. */
    fun differences(manifest: Manifest, models: Collection<AggregateModel<*>>): List<String> {
        val declared = manifest.contexts.flatMap { context ->
            context.aggregates.map { AggregateType(context.name, it.name) to it }
        }.toMap()
        val modelled = models.associateBy { it.type }
        return buildList {
            (modelled.keys - declared.keys).forEach { add("aggregate $it has a model but is not in the Manifest") }
            (declared.keys - modelled.keys).forEach { add("aggregate $it is in the Manifest but has no model") }
            declared.forEach { (type, aggregate) ->
                modelled[type]?.let { addAll(differences(type, aggregate, it)) }
            }
            manifest.contexts.forEach { context ->
                context.commands.filter { it.internal }.forEach { command ->
                    add(
                        "system command ${command.name} of context ${context.name} is internal in the Manifest, " +
                            "which no system command is",
                    )
                }
            }
        }
    }

    /** Fails with every difference between [manifest] and [models], if there is any. */
    fun check(manifest: Manifest, models: Collection<AggregateModel<*>>) {
        val differences = differences(manifest, models)
        if (differences.isNotEmpty()) {
            throw ManifestMismatchException(differences)
        }
    }

    private fun differences(type: AggregateType, aggregate: AggregateManifest, model: AggregateModel<*>): List<String> =
        buildList {
            addAll(aggregateDifferences(type, aggregate, model))
            addAll(commandDifferences(type, aggregate, model))
            addAll(eventDifferences(type, aggregate, model))
            val lifecycle = model.lifecycleCommands.mapNotNull(Lifecycle::nameOf).toSet()
            (aggregate.lifecycle.toSet() - lifecycle).forEach {
                add("lifecycle command $it of $type is in the Manifest but not handled by the model")
            }
            (lifecycle - aggregate.lifecycle.toSet()).forEach {
                add("lifecycle command $it of $type is handled by the model but not in the Manifest")
            }
        }

    /** The differences in its ownership, its id source, its access attributes and its retired events. */
    private fun aggregateDifferences(
        type: AggregateType,
        aggregate: AggregateManifest,
        model: AggregateModel<*>,
    ): List<String> =
        buildList {
            if (aggregate.ownership != model.ownership) {
                add(
                    "aggregate $type is of ownership ${aggregate.ownership} in the Manifest, ${model.ownership} " +
                        "in the model"
                )
            }
            if (aggregate.idSource != model.idSource) {
                add(
                    "aggregate $type takes its id from ${aggregate.idSource} in the Manifest, ${model.idSource} " +
                        "in the model"
                )
            }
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
                            "${values(held, modelled.multiple)} in the model"
                    )
                }
            }
            val retired = aggregate.retired.mapTo(LinkedHashSet()) { fullName(type, it) }
            (retired - model.retiredEvents).forEach {
                add("event $it is retired in the Manifest but not by the model of $type")
            }
            (model.retiredEvents - retired).forEach {
                add("event $it is retired by the model of $type but not in the Manifest")
            }
        }

    /** How many values of [type] an access attribute holds, as a difference names them. */
    private fun values(type: AccessAttributeManifest.Type, multiple: Boolean): String =
        if (multiple) "several $type values" else "one $type value"

    /** The differences in the commands, but for the lifecycle commands, compared apart. */
    private fun commandDifferences(
        type: AggregateType,
        aggregate: AggregateManifest,
        model: AggregateModel<*>,
    ): List<String> =
        buildList {
            val (mounted, decided) = aggregate.domainCommands.partition { it.mounted }
            val listed = decided.mapTo(HashSet()) { fullName(type, it.name) }
            model.commandTypes
                // The kernel's commands, which every aggregate decides, need not be listed.
                .filter { it.type !in SystemCommandGroups.DECIDED_BY_EVERY_AGGREGATE && it.name !in listed }
                .forEach { add("command ${it.name} is decided by the model of $type but not in the Manifest") }
            val listedMounted = mounted.mapTo(HashSet()) { fullName(type, it.name) }
            model.mountedCommandTypes.filter { it.name !in listedMounted }
                .forEach { add("command ${it.name} is mounted by the model of $type but not in the Manifest") }
            mounted.forEach { command ->
                val name = fullName(type, command.name)
                val commandType = model.findMountedCommandType(name)
                if (commandType == null || commandType.name != name) {
                    add("command $name is mounted in the Manifest but the model of $type does not mount it")
                } else {
                    addAll(aliasDifferences(type, name, command, commandType, model::findMountedCommandType))
                    internalDifference(name, command, commandType)?.let(::add)
                }
            }
            decided.forEach { command ->
                val name = fullName(type, command.name)
                val commandType = model.findCommandType(name)
                if (commandType == null || commandType.name != name) {
                    add("command $name is in the Manifest but the model of $type does not decide it")
                } else {
                    addAll(decidedDifferences(type, name, command, commandType, model))
                }
            }
            aggregate.commands.filter { it.system && it.internal }.forEach { command ->
                add("system command ${command.name} of $type is internal in the Manifest, which no system command is")
            }
        }

    /** The differences in [command], named [name], which the model decides as [commandType]. */
    private fun decidedDifferences(
        type: AggregateType,
        name: String,
        command: CommandManifest,
        commandType: CommandType,
        model: AggregateModel<*>,
    ): List<String> =
        buildList {
            addAll(aliasDifferences(type, name, command, commandType, model::findCommandType))
            val creation = model.decider(commandType.type)?.creation
            if (creation != command.creation) {
                add("command $name creates its aggregate ${command.creation} in the Manifest, $creation in the model")
            }
            internalDifference(name, command, commandType)?.let(::add)
            val fromBody = model.idFromBody(commandType.type)
            val idProperty = command.idProperty
            when {
                idProperty != null && !fromBody -> add(
                    "command $name names the id property $idProperty in the Manifest but the model of " +
                        "$type does not read its aggregate's id from its body",
                )

                idProperty == null && fromBody -> add(
                    "command $name has its aggregate's id read from its body by the model of $type but names no id " +
                        "property in the Manifest",
                )

                idProperty != null -> idPropertyDifference(name, idProperty, commandType.type, model)?.let(::add)
            }
        }

    private fun idPropertyDifference(
        name: String,
        manifestProperty: String,
        commandClass: Class<*>,
        model: AggregateModel<*>,
    ): String? {
        val modelProperty = model.idPropertyOf(commandClass)
        if (modelProperty != null) {
            return if (modelProperty == manifestProperty) {
                null
            } else {
                "command $name names the id property $manifestProperty in the Manifest, $modelProperty in the model"
            }
        }
        val known = CommandBodyJson.properties(commandClass) ?: CommandBodyJson.properties(commandClass, WowJson.mapper)
        return if (known != null && manifestProperty !in known) {
            "command $name names the id property $manifestProperty in the Manifest, which ${commandClass.name} " +
                "does not declare"
        } else {
            null
        }
    }

    /**
     * The differences in the former names of [command], named [name], which the model knows as [commandType]: one the
     * Manifest lists that the model does not [find] as that command, and one the model reads that the Manifest does not
     * list.
     */
    private fun aliasDifferences(
        type: AggregateType,
        name: String,
        command: CommandManifest,
        commandType: CommandType,
        find: (String) -> CommandType?,
    ): List<String> =
        buildList {
            val aliases = command.aliases.map { fullName(type, it) }
            aliases.filter { find(it) != commandType }.forEach {
                add("command $name has the former name $it in the Manifest but not in the model of $type")
            }
            (commandType.aliases - aliases.toSet()).forEach {
                add("command $name has the former name $it in the model of $type but not in the Manifest")
            }
        }

    /** The difference in [command]'s internal mark, the Manifest's and its class's ([commandType]); null for none. */
    private fun internalDifference(name: String, command: CommandManifest, commandType: CommandType): String? {
        val internal = commandType.type.isAnnotationPresent(InternalCommand::class.java)
        return when {
            command.internal && !internal ->
                "command $name is internal in the Manifest but its class is not marked @InternalCommand"

            !command.internal && internal ->
                "command $name is marked @InternalCommand by its class but is not internal in the Manifest"

            else -> null
        }
    }

    /**
     * The differences in the events: their names, revisions and former names, both ways, the lifecycle and schedule
     * events every model knows left out.
     */
    private fun eventDifferences(
        type: AggregateType,
        aggregate: AggregateManifest,
        model: AggregateModel<*>,
    ): List<String> =
        buildList {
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
                    add(
                        "event $name is of revision ${event.revision} in the Manifest, ${eventType.revision} in the model"
                    )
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

    /** The classes of the lifecycle and schedule events, which every model knows and no Manifest lists as its own. */
    private val SYSTEM_EVENTS: Set<Class<*>> = (Lifecycle.EVENTS.values + Schedules.EVENTS.values).toSet()

    /** A name of the Manifest as the model names it: one without a dot is within [type]. */
    private fun fullName(type: AggregateType, name: String): String = if ('.' in name) name else "$type.$name"
}

/** A service's Manifest and its models disagree; [differences] lists each difference. */
internal class ManifestMismatchException(val differences: List<String>) :
    IllegalStateException(
        "The Manifest and the aggregate models disagree:\n" +
            differences.joinToString("\n") { "- $it" } +
            "\nRegenerate the Manifest fragments with the Wow Gradle plugin from the compiled classes, and remove " +
            "any stale fragment from the class path.",
    )
