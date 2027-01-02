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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.generate.DeclaredSchemas
import me.ahoo.wow.manifest.tools.generate.GenerationInputs
import me.ahoo.wow.manifest.tools.generate.ModelSchemaGenerator
import me.ahoo.wow.manifest.tools.generate.OverrideUsage
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.AnySetterValues
import me.ahoo.wow.manifest.tools.probe.DashNamedProperties
import me.ahoo.wow.manifest.tools.probe.DeclaredTypeProbe
import me.ahoo.wow.manifest.tools.probe.InternalSerializedProperties
import me.ahoo.wow.manifest.tools.probe.NullContents
import me.ahoo.wow.manifest.tools.probe.PassedOverNames
import me.ahoo.wow.manifest.tools.probe.PolymorphicJsonValues
import me.ahoo.wow.manifest.tools.probe.UnheldEventMembers
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.manifest.tools.probe.UnsupportedShapes
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.manifest.tools.probe.WrittenTypeIdParity
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

/**
 * Completes a Manifest fragment: fills `$defs` with the JSON Schema 2020-12 of every class the fragment refers to,
 * introspected from the compiled classes [classLoader] loads, and sets each aggregate's state schema fingerprint. Its
 * checks read what Wow's JSON writes and reads from the run's [WrittenModels], each payload walked once a run.
 *
 * It holds the order of the run. Each rule is said where it is held:
 *
 * - What a schema says: [ModelSchemaGenerator] of a class as Wow's JSON writes it, [Requiredness] of what a body may
 *   leave out or give as null, [SchemaWords] of titles and descriptions, `ValidationBounds` of Jakarta constraints,
 *   [QueryKeywords] and [QueryIndexes] of the query annotations, [NeutralSchemaKeys] of the definitions' keys.
 * - What introspection cannot read, a custom serializer's class or property, takes the schema [schemaOverrides] gives
 *   ([DeclaredSchemas]), and stops the generation without one. A `@JsonValue` member alone does not: a concrete class
 *   or an enumeration it writes as a scalar is described as that scalar ([JsonValueSchemas]). It stops where it gives
 *   anything else, as a value class does that is met as a type of its own.
 * - What fails the generation, naming each place and the way out: a hidden value that would be answered
 *   ([WriteOnlyMarks], [WriteOnlyAttributes]), a sensitive one that no read masks ([UnmaskableSensitives],
 *   [AnyGetterValues]), a type id whose classes cannot be known ([PolymorphicTypes]), a type of the query protocol
 *   ([StoredQueryTypes]), a name written otherwise than it is read ([DashNamedProperties], [NestedUnwrapping]), and a
 *   declared schema under a key that is no property's ([UnappliedOverrides]).
 */
internal class SchemaIntrospector(
    private val classLoader: ClassLoader,
    private val schemaOverrides: Map<String, String> = emptyMap(),
    private val models: WrittenModels,
    /**
     * Told build warnings: unprobed snapshot classes, module-mangled Kotlin `internal` properties, declared types that
     * could not be probed, and the schema overrides that applied to nothing without failing the build, each by its key.
     */
    private val warn: (String) -> Unit = {},
) {
    private val mapper: JsonMapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

    private class ContractTypes(
        val aggregates: List<AggregateManifest>,
        val types: Map<String, Class<*>>,
        val states: List<Class<*>>,
        val events: List<Class<*>>,
        val commands: List<Class<*>>,
        val responses: List<Class<*>>,
        val requests: List<Class<*>>,
    ) {
        val all: List<Class<*>> = types.values + states
        val payloads: List<Class<*>> = states + events + commands + responses
    }

    /**
     * Fails on what the states, the events and the commands of [fragment] may not hold, which [complete] goes on
     * describing for the service routes: a shape Wow does not support there ([UnsupportedShapes]), and, in a route's
     * request too, a container whose nested `null` its reader refuses ([NullContents]). A build asks it first, so no
     * author is told to mend a shape that is then refused.
     */
    fun requireSupportedShapes(fragment: Manifest) {
        val declared = SchemaOverrideResources.resolveWithSources(classLoader, schemaOverrides, mapper).schemas.keys
        val contract = contractTypesOf(fragment)
        // A type that grows ends here, before a walk of it would not.
        WrittenModelRefusals.requireEarly(all = contract.all, declared = declared, models = models)
        UnsupportedShapes.refuse(contract.states + contract.events, contract.commands, declared, models)
        NullContents.refuse(contract.states + contract.events, contract.commands + contract.requests)
    }

    /**
     * [fragment] with its schemas and fingerprints, refused where a rule of this class's fails. It describes every
     * shape, a state's that [requireSupportedShapes] refuses among them: a build asks that first.
     */
    fun complete(fragment: Manifest): Manifest {
        val overrides = SchemaOverrideResources.resolveWithSources(classLoader, schemaOverrides, mapper)
        val declaredOverrides = overrides.schemas
        val usage = OverrideUsage()
        val contract = contractTypesOf(fragment)
        val told = HashSet<String>()
        val warnOnce = { warning: String -> if (told.add(warning)) warn(warning) }
        verifyContractTypes(fragment, contract, declaredOverrides.keys, warnOnce)
        val declared = DeclaredSchemas(declaredOverrides, usage)
        val anyGetters = AnyGetterValues(declared)
        val marks = WriteOnlyMarks()
        val leftOut = UnwrappedMembers.leftOutOf(
            contract.responses,
            contract.states + contract.events + contract.commands + contract.requests,
            models,
        )
        val inputs = GenerationInputs(
            models,
            declaredOverrides,
            contract.states.toSet(),
            leftOut,
            anyGetters,
            marks,
            usage = usage,
        )
        val generator = ModelSchemaGenerator(inputs, ::loadOrNull)
        val generated = generator.generate(contract.types, fragment.defs.keys)
        // No sensitive value among an any-getter's entries, under keys no schema declares (#7771).
        anyGetters.requireUnsensitive { key, type -> generator.generateType(key, type, fragment.defs.keys) }
        // Once every class is described, an any-getter's values among them, what would answer a value its author hid.
        requireHiddenUnanswered(marks, contract.aggregates)
        val normalized = NeutralSchemaKeys.rewrite(fragment, generated.schemas, ::loadOrNull)
        val defs = normalized.defs
        verifyGeneratedDefs(normalized, defs)
        verifyWrittenModels(fragment, contract, normalized, defs, declaredOverrides.keys, warnOnce)
        // Last, once every schema is written: only a declared schema copied into one counts as applied.
        UnappliedOverrides(overrides, ::loadOrNull, warnOnce).requireNoneInvalid(usage.applied)
        val indexedDefs = (defs + queryIndexes(normalized, generated.propertyIndexes, defs)).toSortedMap()
        return withFingerprints(normalized, defs).copyWith(defs = indexedDefs)
    }

    private fun contractTypesOf(fragment: Manifest): ContractTypes {
        val aggregates = fragment.contexts.flatMap { it.aggregates }
        val types = fragment.unresolvedSchemaRefs.map(Manifest::schemaKey)
            .filterNot { it.startsWith(CommandRoutes.SYSTEM_SEGMENT_PREFIX) }.associateWith(::load) +
            systemBodies(fragment)
        val states = aggregates.map { load(Manifest.schemaKey(it.state.schema)) }
        val events = aggregates.flatMap { it.events }.mapNotNull { types[Manifest.schemaKey(it.schema)] }
        val commands = (fragment.contexts.flatMap { it.commands } + aggregates.flatMap { it.commands })
            .mapNotNull { types[Manifest.schemaKey(it.schema)] }
        // A service route's response is written by Jackson too; its request is read by WowJson.
        val responses = fragment.contexts.flatMap { it.routes }.mapNotNull { it.response }.flatMap(Manifest::refsOf)
            .filter(Manifest::isSchemaRef).mapNotNull { types[Manifest.schemaKey(it)] }
        val requests = fragment.contexts.flatMap { it.routes }.mapNotNull { it.request }.flatMap(Manifest::refsOf)
            .filter(Manifest::isSchemaRef).mapNotNull { types[Manifest.schemaKey(it)] }
        return ContractTypes(aggregates, types, states, events, commands, responses, requests)
    }

    private fun verifyWrittenModels(
        fragment: Manifest,
        contract: ContractTypes,
        normalized: Manifest,
        defs: Map<String, Any?>,
        declaredOverrides: Set<String>,
        warnOnce: (String) -> Unit,
    ) {
        // Closed-world refusal of unclassed shapes, #7959 round-trip checks, and schema-vs-WrittenModel parity (#7812).
        WrittenModelRefusals.requireSupported(
            all = contract.all,
            statesAndEvents = contract.states + contract.events,
            commands = contract.commands,
            responses = contract.responses,
            requests = contract.requests,
            declared = declaredOverrides,
            models = models,
            warn = warnOnce,
        )
        // An any-setter whose value type the Manifest does not describe, so a lost field or precision loss would go
        // unseen (#11115). Runs after structural round-trip checks so broken shapes keep their own error message.
        AnySetterValues.refuse(fragment, contract.types, models)
        // Custom inclusion filters (@JsonInclude(CUSTOM)) are refused on states, events, and commands even with schemaOverrides.
        UnsupportedShapes.refuseCustomInclusions(
            contract.states + contract.events,
            contract.commands,
            declaredOverrides,
            models,
        )
        DeclaredTypeProbe.requireRoundTrips(
            contract.states + contract.events,
            contract.commands,
            declaredOverrides,
            models,
            warnOnce,
        )
        WrittenTypeIdParity.require(normalized, defs, declaredOverrides, models, ::loadOrNull)
    }

    /** [manifest] with the fingerprint of each aggregate's state, whose schema [defs] holds. */
    private fun withFingerprints(manifest: Manifest, defs: Map<String, Any?>): Manifest = manifest.copyWith(
        contexts =
        manifest.contexts.map { context ->
            context.copyWith(
                aggregates =
                context.aggregates.map { aggregate ->
                    val fingerprint = fingerprint(stateClassOf(aggregate.state.schema, defs))
                    aggregate.copyWith(state = aggregate.state.copyWith(fingerprint = fingerprint))
                },
            )
        },
    )

    private fun verifyGeneratedDefs(normalized: Manifest, defs: Map<String, Any?>) {
        // A sensitive value is under names a query path can take, or every masked read of its payload would refuse it.
        val unmaskable = UnmaskableSensitives.problems(normalized.contexts, defs)
        check(unmaskable.isEmpty()) { UnmaskableSensitives.problem(unmaskable) }
        // Nor below a recursive reference, which no path reaches.
        val recursive = UnmaskableSensitives.recursions(normalized.contexts, defs)
        check(recursive.isEmpty()) { UnmaskableSensitives.recursionProblem(recursive) }
        // A walk follows a $ref of #/$defs/<key> alone: any other reference, wherever it sits, is refused (#7691).
        requireFollowed(defs)
        // A write-only property is removed by its name: where that would not be decided, refused (#7711).
        UnmaskableSensitives.requireRemovable(normalized.contexts, defs)
        // Nor in a shape no read masks as strings ([me.ahoo.wow.manifest.SensitiveSchemas], which the reader asks too).
        val unmasked = UnmaskableSensitives.unmasked(normalized.contexts, defs)
        check(unmasked.isEmpty()) { UnmaskableSensitives.unmaskedProblem(unmasked) }
        // An alias names one field of each payload, or the reader refuses the payload's schema.
        val aliases = QueryAliasPlaces.problems(normalized.contexts, defs)
        check(aliases.isEmpty()) { QueryAliasPlaces.problem(aliases) }
    }

    private fun stateClassOf(schemaRef: String, defs: Map<String, Any?>): Class<*> {
        val binary = Schemas(defs).classNameAt(schemaRef) ?: Manifest.schemaKey(schemaRef)
        return load(binary)
    }

    /** The classes of the system commands [fragment] lists, by their full names, that its defs do not hold. */
    private fun systemBodies(fragment: Manifest): Map<String, Class<*>> =
        fragment.contexts.flatMap { context -> context.commands + context.aggregates.flatMap { it.commands } }
            .filter { it.system }.map { Manifest.schemaKey(it.schema) }.distinct().filter { it !in fragment.defs }
            .mapNotNull { name -> SYSTEM_BODIES[name]?.let { name to it } }.toMap()

    /**
     * The state schemas of [fragment] that declare query indexes, with their `x-wow-index` ([QueryIndexes]); fails
     * on an invalid index, on a name repeated within a context, and on such a state shared by several aggregates.
     */
    private fun queryIndexes(
        fragment: Manifest,
        propertyIndexes: (Class<*>) -> List<PropertyIndex>,
        defs: Map<String, Any?>,
    ): Map<String, Any?> {
        val indexed = mutableMapOf<String, String>()
        return fragment.contexts.flatMap { context ->
            val names = mutableMapOf<String, String>()
            context.aggregates.mapNotNull { aggregate ->
                val key = Manifest.schemaKey(aggregate.state.schema)
                val state = stateClassOf(aggregate.state.schema, defs)
                val indexes = QueryIndexes.of(
                    aggregate.name,
                    state,
                    propertyIndexes(state),
                    defs,
                    aggregate.access.map { it.name },
                    stateKey = key,
                )
                if (indexes.isEmpty()) return@mapNotNull null
                val owner = "${context.name}.${aggregate.name}"
                indexed.put(state.name, owner)?.let { other ->
                    error(
                        "The state ${state.name} declares query indexes, so it is the state of one aggregate " +
                            "only, but $other and $owner share it."
                    )
                }
                indexes.forEach { index ->
                    val name = index.getValue("name") as String
                    names.put(name, owner)?.let { other ->
                        error(
                            "The query index name $name is declared twice in the context ${context.name}: by " +
                                "$other and $owner."
                        )
                    }
                }
                @Suppress("UNCHECKED_CAST")
                val schema = defs[key] as Map<String, Any?>
                key to schema + (QueryKeywords.INDEX_KEYWORD to indexes)
            }
        }.toMap()
    }

    private fun load(binaryName: String): Class<*> = Class.forName(binaryName, false, classLoader)

    private fun loadOrNull(binaryName: String): Class<*>? =
        try {
            load(binaryName)
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: LinkageError) {
            null
        }

    /**
     * Fails on what would answer a value its author hid from every read, once every class is described: a write-only
     * mark Wow's JSON does not take ([WriteOnlyMarks.requireTaken], #7835), and an access attribute of [aggregates]
     * whose value Wow's JSON reads and writes under none of its names, which every read would answer as
     * `access.<name>` ([WriteOnlyAttributes], #7849).
     */
    private fun requireHiddenUnanswered(marks: WriteOnlyMarks, aggregates: List<AggregateManifest>) {
        marks.requireTaken()
        WriteOnlyAttributes.require(aggregates, ::load)
    }

    private fun verifyContractTypes(
        fragment: Manifest,
        contract: ContractTypes,
        declaredOverrides: Set<String>,
        warnOnce: (String) -> Unit,
    ) {
        val all = contract.all
        val payloads = contract.payloads
        WrittenModelRefusals.requireEarly(all = all, declared = declaredOverrides, models = models)
        // A dash-named Kotlin property is written under its getter's name cut at the dash: its own cause, ahead of
        // the reads it leaves unwritten (#9077). A class only a route reads, as its request, is read by its own names.
        val requestSet = contract.requests.toSet()
        DashNamedProperties.refuse(all.filterNot { it in requestSet && it !in payloads }, models)
        val held = all.distinct().flatMap { StoredQueryTypes.of(it, models) }
        check(held.isEmpty()) { StoredQueryTypes.problem(held) }
        val rewritten = NestedUnwrapping.problems(payloads, models)
        check(rewritten.isEmpty()) { NestedUnwrapping.problem(rewritten) }
        val unread = ParameterMarks.problems(payloads, models)
        check(unread.isEmpty()) { ParameterMarks.problem(unread) }
        UnsignedValueClasses.refuse(payloads, models)
        UnreadValueClasses.refuse(
            contract.states + contract.events,
            contract.commands + contract.requests,
            contract.responses,
            models,
        )
        PolymorphicJsonValues.refuse(
            contract.states + contract.events + contract.responses,
            contract.commands + contract.requests,
            models,
        )
        val uncarried = CommandBodyProperties.problems(fragment, contract.types)
        check(uncarried.isEmpty()) { CommandBodyProperties.problem(uncarried) }
        val unwritten = UnwrittenReads.problems(fragment, contract.types, models)
        check(unwritten.isEmpty()) { UnwrittenReads.problem(unwritten) }
        // A state's member a sourcing function can assign that Wow's JSON does not write and read back (#9181).
        val unheld = UnheldStateMembers.problems(fragment, contract.types, models, warnOnce)
        check(unheld.isEmpty()) { UnheldStateMembers.problem(unheld) }
        // An event's member that Wow's JSON does not write and read back (#9188, #9839, #10001).
        val unheldEvents = UnheldEventMembers.problems(fragment, contract.types, models, warnOnce)
        check(unheldEvents.isEmpty()) { UnheldEventMembers.problem(unheldEvents) }
        // A Kotlin `internal` property written or read under its `$<module>`-mangled JVM name (#10571).
        InternalSerializedProperties.warn(all, models, warnOnce)
        // A name that the Manifest says an event or a command reads, which Jackson passes over (#10338).
        PassedOverNames.refuse(fragment, contract.types, models)
        val unknowable = PolymorphicTypes.problems(all, declaredOverrides, models)
        check(unknowable.isEmpty()) { PolymorphicTypes.problem(unknowable) }
        val reshaped = FormatShapes.problems(all, declaredOverrides, models)
        check(reshaped.isEmpty()) { FormatShapes.problem(reshaped) }
        requireFinalEnumHandlerKeys(fragment, contract.types)
    }

    /**
     * Refuses compiled-library enums with constant-specific bodies used as command or event keys: KSP2 reports
     * deserialized enums as `FINAL` with no entry bodies, whereas their constants are anonymous subclasses at run time
     * (`constant.javaClass != enumClass`) and exact class lookup would miss them.
     */
    private fun requireFinalEnumHandlerKeys(fragment: Manifest, types: Map<String, Class<*>>) {
        val bad = fragment.contexts.flatMap { context ->
            context.aggregates.flatMap { aggregate ->
                val owner = "${context.name}.${aggregate.name}"
                val commands = aggregate.commands.filter { !it.mounted && !it.system }.mapNotNull { command ->
                    types[Manifest.schemaKey(command.schema)]?.takeIf(::isBodiedEnum)
                        ?.let { "$owner command ${it.name}" }
                }
                val events = aggregate.events.mapNotNull { event ->
                    types[Manifest.schemaKey(event.schema)]?.takeIf(::isBodiedEnum)
                        ?.let { "$owner event ${it.name}" }
                }
                commands + events
            }
        }
        check(bad.isEmpty()) {
            "Handler keys must be final classes, not enums with constant bodies whose constants are subclasses " +
                "(so exact class lookup misses them): ${bad.joinToString()}. Make the enum plain (no constant " +
                "bodies), or use a sealed hierarchy of final classes."
        }
    }

    private fun isBodiedEnum(type: Class<*>): Boolean =
        type.isEnum && type.enumConstants.any { it.javaClass != type }

    /** The fingerprint of [stateType]'s JSON, as a snapshot of it carries. */
    private fun fingerprint(stateType: Class<*>): String = StateJson.fingerprint(stateType)

    /** Fails where a schema of [defs] holds a reference no walk follows ([SensitiveSchemas.unfollowed]). */
    private fun requireFollowed(defs: Map<String, Any?>) {
        val unfollowed = defs.flatMap { (key, schema) -> SensitiveSchemas.unfollowed(schema).map { "$key: $it" } }
        check(unfollowed.isEmpty()) { unfollowedProblem(unfollowed) }
    }

    /** The failure of the references no walk follows, each by its definition and place ([SensitiveSchemas.unfollowed]). */
    private fun unfollowedProblem(problems: List<String>): String =
        "Schemas that refer where no walk follows: ${problems.joinToString("; ")}. Wow's reader, its masks and the " +
            "build's checks follow a \$ref of #/\$defs/<key> alone, so a node refuses every masked read of a payload " +
            "whose schema holds another reference: write a \$ref of #/\$defs/<the class's binary name>."
    internal companion object {
        /**
         * The revision of the rules this generator writes schemas by. Committed baselines record it beside `line`
         * ([Baseline.GENERATOR_REVISION]), so a later Wow release that changes how schemas are generated bumps this
         * number and the gate reports the generator-revision change instead of false breaking changes (#8551).
         */
        const val REVISION: Int = 3

        /**
         * The earliest one still compared with this, as the comparison reads what each later one says: 2 how Jackson
         * reads a class ([JsonReading.SINCE]); 3 each class once, as a definition of its own, and where a union has its
         * type id (`x-wow-type-id`), what revision 2 spelled otherwise being read as the same (#10484).
         */
        const val COMPARED_SINCE: Int = 1

        /** The body classes of the system commands a fragment may list, by their full names. */
        private val SYSTEM_BODIES: Map<String, Class<*>> = SystemCommandGroups.LISTED_BY_A_CONTRACT.commands
    }
}
