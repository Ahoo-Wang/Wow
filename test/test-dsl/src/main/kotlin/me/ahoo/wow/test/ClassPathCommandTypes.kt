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

package me.ahoo.wow.test

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandTypes
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.spi.call.RouteCommandNames
import me.ahoo.wow.spi.json.BodyAggregateIds
import tools.jackson.databind.json.JsonMapper
import java.util.concurrent.ConcurrentHashMap

/**
 * Names the commands a saga under test derives as the runtime does, from what a domain module's
 * test class path carries: the Manifest fragments of its own modules (each [ModelProvider.fragment]) and the peer
 * contracts of the api jars it depends on ([CONTRACT], one per jar). A command class is decided by the aggregates
 * whose contract lists a command whose schema definition carries its `x-wow-class`, a mounted command left out, so a
 * handler that leaves a command's ref out sends it where the service would, to the aggregate its body names when its
 * contract reads the id from there ([aggregateIdOf]). A command's name on a target ([nameOf]) is the one the target's
 * contract gives its class, as a node's contract directory names it, and none when that contract lists no command of
 * the class or no contract on the class path describes the target: a schedule of it is then the code's mistake, as on a
 * node. [withModels] names the commands of the models a specification is given by the models first.
 *
 * The same Manifests declare each context's rejection codes ([errorsOf]), which a rejection the specification hands
 * over is checked against, and each command's routes, by which a command that names no aggregate is admitted or
 * refused ([needsAggregateId]).
 *
 * A contract that cannot be read is skipped: the specification checks the saga, not the build that packaged it.
 */
internal class ClassPathCommandTypes(
    private val aggregates: Map<String, List<AggregateType>>,
    private val errors: Map<String, Set<String>> = emptyMap(),
    /** The property each command's body names its aggregate in, by its binary class name, for those whose body does. */
    private val idProperties: Map<String, String> = emptyMap(),
    /** The binary class names of the commands every route of which names an aggregate id ([needsAggregateId]). */
    private val addressedById: Set<String> = emptySet(),
    /**
     * The full type name (`ctx.agg.Command`) of each command class on each aggregate type (`ctx.agg`) whose contract
     * lists it, a mounted or system command left out, the first contract's on a conflict: a node's `CommandIndex`.
     */
    private val typesByClass: Map<String, Map<String, String>> = emptyMap(),
    /**
     * The canonical derived name (first alias, else current full type name) of each command class on each aggregate
     * type whose contract lists it, matching `CommandIndex.derivedNameOf`.
     */
    private val derivedByClass: Map<String, Map<String, String>> = emptyMap(),
    /**
     * The canonical derived name of each mounted command class on each aggregate type whose Manifest fragment lists
     * it, used by service-route tests (`routeCall`, #11094); excluded from saga [aggregatesOf]/[derivedNameOf].
     */
    private val mountedDerivedByClass: Map<String, Map<String, String>> = emptyMap(),
) : CommandTypes {
    override fun nameOf(target: AggregateType, command: Class<*>): String? =
        typesByClass[command.name]?.get(target.toString())

    override fun derivedNameOf(target: AggregateType, command: Class<*>): String? =
        derivedByClass[command.name]?.get(target.toString()) ?: nameOf(target, command)

    override fun aggregatesOf(command: Class<*>): List<AggregateType> =
        aggregates[command.name].orEmpty()

    override fun aggregateIdOf(target: AggregateType, command: Any): String? =
        idProperties[command.javaClass.name]?.let {
            BodyAggregateIds.ofCommand(command, it)
        }

    /**
     * Whether a [command] of this class must name its aggregate: every route its contract lists names one (`{id}`),
     * as the service admits it. A command that may leave its id out has a route without one: a creation, whose id
     * admission generates, an `@Unaddressed` command, whose transformer finds its aggregate, and a command of an
     * aggregate whose id is its owner's. False for a class no contract on the class path lists.
     */
    fun needsAggregateId(command: Class<*>): Boolean = command.name in addressedById

    /**
     * Resolves stable command names for service-route calls under test ([routeCall], #11094), covering decided
     * commands from local Manifest fragments and peer contracts plus mounted commands from local Manifest fragments.
     */
    fun routeCommandNames(): RouteCommandNames = RouteCommandNames { type, command ->
        val target = type?.toString()
            ?: (aggregatesOf(command).map { it.toString() } + mountedDerivedByClass[command.name]?.keys.orEmpty())
                .distinct()
                .singleOrNull()
            ?: return@RouteCommandNames null
        derivedByClass[command.name]?.get(target)
            ?: mountedDerivedByClass[command.name]?.get(target)
    }

    /**
     * The rejection codes the context of [type] declares, by its Manifest on the class path; null when none
     * describes that context.
     */
    fun errorsOf(type: AggregateType): Set<String>? = errors[type.context]

    /**
     * These command types, those of [models] first, as a node's context names its own aggregates' commands by its
     * models before the contracts ([nameOf] of an aggregate type of [models] is its model's command of the class, or
     * none): the models a specification is given, read each time.
     */
    fun withModels(models: () -> Collection<AggregateModel<*>>): CommandTypes = object : CommandTypes {
        override fun nameOf(target: AggregateType, command: Class<*>): String? {
            modelOf(target)?.let { model -> return model.commandTypes.firstOrNull { it.type == command }?.name }
            return this@ClassPathCommandTypes.nameOf(target, command)
        }

        override fun derivedNameOf(target: AggregateType, command: Class<*>): String? {
            modelOf(target)?.let { model ->
                return model.commandTypes.firstOrNull { it.type == command }?.let { it.aliases.firstOrNull() ?: it.name }
            }
            return this@ClassPathCommandTypes.derivedNameOf(target, command)
        }

        override fun aggregatesOf(command: Class<*>): List<AggregateType> {
            val local = models().filter { model -> model.commandTypes.any { it.type == command } }.map { it.type }
            return (local + this@ClassPathCommandTypes.aggregatesOf(command)).distinct()
        }

        override fun aggregateIdOf(target: AggregateType, command: Any): String? {
            modelOf(target)?.let { model -> return model.aggregateIdOf(command) }
            return this@ClassPathCommandTypes.aggregateIdOf(target, command)
        }

        override fun classOf(target: AggregateType, name: String): Class<*>? =
            modelOf(target)?.findCommandType(name)?.type

        private fun modelOf(target: AggregateType): AggregateModel<*>? = models().firstOrNull { it.type == target }
    }

    companion object {
        /** The resource of an api jar's peer contract (`PeerContracts.RESOURCE` of `:manifest`). */
        const val CONTRACT: String = "META-INF/wow/contract.json"

        private const val DEFS_PREFIX = "#/\$defs/"
        private const val CLASS_KEYWORD = ManifestKeywords.CLASS

        private val mapper = JsonMapper.builder().build()

        private val loaded = ConcurrentHashMap<ClassLoader, ClassPathCommandTypes>()

        /** The command types of the class path of [classLoader], read once per class loader. */
        fun of(classLoader: ClassLoader = Thread.currentThread().contextClassLoader): ClassPathCommandTypes =
            loaded.computeIfAbsent(classLoader, ::read)

        private fun read(classLoader: ClassLoader): ClassPathCommandTypes {
            val providers = runCatching { ModelProvider.load(classLoader) }.getOrDefault(emptyList())
            val fragments = providers.mapNotNull { classLoader.getResource(it.fragment) }
            val contracts = classLoader.getResources(CONTRACT).toList()
            val aggregates = LinkedHashMap<String, MutableSet<AggregateType>>()
            val errors = LinkedHashMap<String, MutableSet<String>>()
            val idProperties = LinkedHashMap<String, String>()
            val addressedById = LinkedHashSet<String>()
            val typesByClass = LinkedHashMap<String, LinkedHashMap<String, String>>()
            val derivedByClass = LinkedHashMap<String, LinkedHashMap<String, String>>()
            val mountedDerivedByClass = LinkedHashMap<String, LinkedHashMap<String, String>>()
            val localFragments = fragments.toSet()
            (fragments + contracts).distinct().forEach { resource ->
                val manifest = runCatching {
                    resource.openStream().use { mapper.readValue(it.readBytes(), Map::class.java) }
                }.getOrNull() ?: return@forEach
                commandsOf(manifest).forEach { (binary, type) -> aggregates.getOrPut(binary, ::LinkedHashSet) += type }
                errorsOf(manifest).forEach { (context, codes) -> errors.getOrPut(context, ::LinkedHashSet) += codes }
                idProperties += idPropertiesOf(manifest)
                addressedById += addressedByIdOf(manifest)
                typesOf(manifest).forEach { (binary, target, type) ->
                    typesByClass.getOrPut(binary, ::LinkedHashMap).putIfAbsent(target, type)
                }
                derivedTypesOf(manifest).forEach { (binary, target, derived) ->
                    derivedByClass.getOrPut(binary, ::LinkedHashMap).putIfAbsent(target, derived)
                }
                if (resource in localFragments) {
                    mountedDerivedTypesOf(manifest).forEach { (binary, target, derived) ->
                        mountedDerivedByClass.getOrPut(binary, ::LinkedHashMap).putIfAbsent(target, derived)
                    }
                }
            }
            return ClassPathCommandTypes(
                aggregates.mapValues { it.value.toList() },
                errors,
                idProperties,
                addressedById,
                typesByClass,
                derivedByClass,
                mountedDerivedByClass,
            )
        }

        /** The rejection codes each context of a Manifest declares, by context name. */
        internal fun errorsOf(manifest: Map<*, *>): Map<String, List<String>> =
            manifest.objects("contexts").mapNotNull { context ->
                val name = context["name"] as? String ?: return@mapNotNull null
                name to context.objects("errors").mapNotNull { it["code"] as? String }
            }.toMap()

        /** The JVM binary class name (`x-wow-class`) of a schema reference in [manifest]'s `$defs`, or null. */
        private fun classNameOf(manifest: Map<*, *>, schema: String?): String? {
            val key = schema?.takeIf { it.startsWith(DEFS_PREFIX) }?.removePrefix(DEFS_PREFIX) ?: return null
            val def = (manifest["\$defs"] as? Map<*, *>)?.get(key) as? Map<*, *> ?: return null
            return def[CLASS_KEYWORD] as? String
        }

        /** Each command a Manifest's contexts list, by its binary class name (`x-wow-class`), with the aggregate type. */
        internal fun commandsOf(manifest: Map<*, *>): List<Pair<String, AggregateType>> =
            manifest.objects("contexts").flatMap { context ->
                val contextName = context["name"] as? String ?: return@flatMap emptyList()
                context.objects("aggregates").flatMap { aggregate ->
                    val aggregateName = aggregate["name"] as? String ?: return@flatMap emptyList()
                    aggregate.objects("commands").filterNot { it["mounted"] == true }.mapNotNull { command ->
                        classNameOf(
                            manifest,
                            command["schema"] as? String
                        )?.let { it to AggregateType(contextName, aggregateName) }
                    }
                }
            }

        /**
         * Each command a Manifest's aggregates list, a mounted or system one left out: its binary class name
         * (`x-wow-class`), its aggregate type (`ctx.agg`) and its full type name (`ctx.agg.Command`).
         */
        internal fun typesOf(manifest: Map<*, *>): List<Triple<String, String, String>> =
            decidedCommandsOf(manifest).map { cmd -> Triple(cmd.binary, cmd.target, "${cmd.target}.${cmd.name}") }

        /**
         * Each command a Manifest's aggregates list, a mounted or system one left out: its binary class name
         * (`x-wow-class`), its aggregate type (`ctx.agg`), and its canonical derived name (first alias, qualified
         * with target when it has no dot, else `ctx.agg.Command`).
         */
        internal fun derivedTypesOf(manifest: Map<*, *>): List<Triple<String, String, String>> =
            commandsOf(manifest, mounted = false).map(::toDerivedTriple)

        internal fun mountedDerivedTypesOf(manifest: Map<*, *>): List<Triple<String, String, String>> =
            commandsOf(manifest, mounted = true).map(::toDerivedTriple)

        private fun toDerivedTriple(cmd: ManifestCommand): Triple<String, String, String> {
            val derived = cmd.firstAlias?.let { if ('.' in it) it else "${cmd.target}.$it" }
                ?: "${cmd.target}.${cmd.name}"
            return Triple(cmd.binary, cmd.target, derived)
        }

        private data class ManifestCommand(
            val binary: String,
            val target: String,
            val name: String,
            val firstAlias: String?,
        )

        private fun decidedCommandsOf(manifest: Map<*, *>): List<ManifestCommand> =
            commandsOf(manifest, mounted = false)

        private fun commandsOf(manifest: Map<*, *>, mounted: Boolean): List<ManifestCommand> =
            manifest.objects("contexts").flatMap { context ->
                val contextName = context["name"] as? String ?: return@flatMap emptyList()
                context.objects("aggregates").flatMap { aggregate ->
                    val target = "$contextName.${aggregate["name"] as? String ?: return@flatMap emptyList()}"
                    aggregate.objects("commands")
                        .filter { (it["mounted"] == true) == mounted && it["system"] != true }
                        .mapNotNull { command ->
                            val binary = classNameOf(manifest, command["schema"] as? String) ?: return@mapNotNull null
                            val name = command["name"] as? String ?: return@mapNotNull null
                            val firstAlias = (command["aliases"] as? List<*>)?.firstOrNull() as? String
                            ManifestCommand(binary, target, name, firstAlias)
                        }
                }
            }

        /** The property each command of a Manifest's aggregates names its aggregate in, by its binary class name. */
        internal fun idPropertiesOf(manifest: Map<*, *>): Map<String, String> =
            manifest.objects("contexts").flatMap { it.objects("aggregates") }.flatMap { it.objects("commands") }
                .mapNotNull { command ->
                    val binary = classNameOf(manifest, command["schema"] as? String) ?: return@mapNotNull null
                    (command["idProperty"] as? String)?.let { binary to it }
                }.toMap()

        /** The binary class names of a Manifest's commands that list routes, each naming an aggregate id (`{id}`). */
        internal fun addressedByIdOf(manifest: Map<*, *>): Set<String> =
            manifest.objects("contexts").flatMap { it.objects("aggregates") }.flatMap { it.objects("commands") }
                .mapNotNull { command ->
                    val routes = command.objects("routes").mapNotNull { it["path"] as? String }
                    classNameOf(
                        manifest,
                        command["schema"] as? String
                    )?.takeIf { routes.isNotEmpty() && routes.all { ID in it } }
                }.toSet()

        private const val ID = "{id}"

        private fun Map<*, *>.objects(key: String): List<Map<*, *>> =
            (this[key] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
    }
}
