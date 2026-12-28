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
import me.ahoo.wow.manifest.tools.probe.PassedOverNames
import me.ahoo.wow.manifest.tools.probe.PolymorphicJsonValues
import me.ahoo.wow.manifest.tools.probe.UnheldEventMembers
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.manifest.tools.probe.WrittenTypeIdParity
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

/**
 * Completes a Manifest fragment: fills `$defs` with the JSON Schema 2020-12 of every class the
 * fragment refers to, introspected from the compiled classes [classLoader] loads, and sets each aggregate's state
 * schema fingerprint. Its checks read what Wow's JSON writes and reads from the run's [WrittenModels], each payload
 * walked once a run.
 *
 * - Schemas are generated directly from the walked [WrittenModels] ([ModelSchemaGenerator]), so they follow what
 *   Jackson writes: `@JsonProperty` names (also on a Kotlin constructor parameter, as Jackson reads them),
 *   `@JsonNaming`, `@JsonIgnore`, `@JsonValue` and `@JsonProperty` enums. Whether a property is required and whether
 *   it takes null is Jackson's answer for the class being described, as Wow's JSON reads it ([Requiredness]): a
 *   property its creator takes is required when Wow's JSON refuses a body without it, and a non-null Kotlin property
 *   of a class body (a state's `var name: String = ""`), which Wow's JSON always writes, is required too. A property
 *   is `writeOnly` when Wow's JSON reads it from a body and writes none of it, as Jackson's descriptions of that class
 *   for reading and for writing say, and a write-only mark Wow's JSON does not take, of a property it writes, fails
 *   the generation, naming the property and where the mark stands ([WriteOnlyMarks]). So does an access attribute
 *   (`@Access`) whose value Wow's JSON reads and writes under none of its names, by the same descriptions of its
 *   state's class, naming the state and the member ([WriteOnlyAttributes]); the model processor refuses one marked
 *   write-only at compile time.
 * - A computed property, a getter Jackson writes with no field behind it (`val total: Int get() = ...`), is a property
 *   of the schema too, named as Jackson writes it and `readOnly`: a snapshot holds it, so a query may name it, and
 *   nothing reads it back. It is required unless its Kotlin type is nullable, and carries the query keywords of its
 *   annotations and value type as a field does.
 * - A polymorphic type (`@JsonTypeInfo`) is a definition of the alternatives of the classes Wow's JSON writes its
 *   values as (`anyOf`), each with its discriminator, and the base class's `x-wow-class`: the subtypes its
 *   `@JsonSubTypes` lists, or a Kotlin or Java sealed type's subclasses. One whose classes cannot be known (an open or
 *   abstract class that lists none) fails the generation, naming where it is held and what to declare
 *   ([PolymorphicTypes]).
 * - A type and a property carry their words ([SchemaWords]): `title` is the `@Summary`, `description` the
 *   `@Description`; a command's or an event's description is else the one its fragment entry carries, which the
 *   compiler also reads from the KDoc (.1c).
 * - The body of each system command the fragment lists (`wow.lifecycle.TransferOwner`, `wow.snapshot.RebuildSnapshot`,
 *   `wow.schedule.EnableJob`) is a definition keyed by that full name, introspected from its class (`SYSTEM_BODIES`) like
 *   a command's.
 * - Every type the fragment refers to, and every class, enumeration and polymorphic type those hold, is one
 *   definition, however often it is used, written under its JVM binary name (`a.b.Outer$Inner`; a parameterized one as
 *   `a.b.Page(a.b.Item)`, an argument nullable where it is used followed by `?`, `a.b.Box(java.lang.String?)`), as the
 *   fragment's references name it, and keyed by what it is once all are written ([NeutralSchemaKeys]). A nullable
 *   reference to a definition is `anyOf` of `{"type": "null"}` and the reference, and no key names a nullable variant
 *   of a type. A scalar and a property's list, set, array or map are no named types: each is written where it is used,
 *   an element or a value nullable as its Kotlin type argument is.
 * - A custom serializer is opaque to introspection: [schemaOverrides] gives the schema of such a class, by binary
 *   name, or of such a property, by its declaring class's binary name, `#` and its declared name, and the generation
 *   stops for one until it has it ([DeclaredSchemas]). So it does for a value type (a Kotlin value class, a class or
 *   an enumeration with a `@JsonValue` member) wherever it is met as a type of its own, whatever its member writes, an
 *   enumeration's being no scalar, for a value class held as a property the JVM holds as another value than is written
 *   ([ValueClassProperties]), and for a value type unwrapped: Jackson writes its member's value, which the class's own
 *   properties do not describe.
 * - A member's Jakarta Bean Validation constraints become the validation keywords of its schema: `@NotBlank` is
 *   `minLength: 1`, `@Positive` is `exclusiveMinimum: 0`, `@Size` is `minLength`/`maxLength` (`minItems`/`maxItems` on
 *   a collection), `@Min`/`@Max` and `@DecimalMin`/`@DecimalMax` the bounds, `@Pattern` the `pattern`, `@Email` the
 *   `email` format. They do not decide requiredness or nullability, which follow what Wow's JSON reads: a `@NotNull`
 *   makes neither a nullable Kotlin type nor a Java reference required or never null.
 * - The query field annotations of `wow-query-api` become `x-wow-*` keywords of the property schemas
 *   ([QueryKeywords]), and the `@QueryIndex` declarations of a state the `x-wow-index` of its schema
 *   ([QueryIndexes]); an invalid declaration fails the generation.
 * - The fingerprint is the shape of the state's JSON as Wow writes it ([StateJson.fingerprint]), the one a snapshot
 *   is written under.
 * - A command, an event, a state or a service route that holds a type of Wow's query protocol, anywhere in what Wow
 *   writes of it, fails the generation, naming each path to one ([StoredQueryTypes]): Wow's JSON does not read them
 *   back in domain payloads.
 * - A state, an event or a command that holds a `@Sensitive` value under a property name no query path can name (a
 *   nested class's `WRAPPER_OBJECT` type id, `Shape$Pin`) fails the generation, naming each path to one
 *   ([UnmaskableSensitives]): Wow masks by query path, so every masked read of it would fail. So does one that holds a
 *   recursive type whose values hold a `@Sensitive` value, naming the cycle: no path reaches a value below the
 *   recursion, which a masked read would answer raw.
 * - A class whose any-getter's map can hold a `@Sensitive` value, by its values' declared type at any depth or by its
 *   keys, fails the generation, naming the class, the any-getter and the sensitive type or property, as does one whose
 *   values' class the generator cannot describe ([AnyGetterValues]): Wow's JSON writes the entries under keys the
 *   schema does not declare, which no read masks.
 * - A class a state, an event, a command or a service route reaches with a Kotlin property named with a dash whose
 *   getter no `@get:JsonProperty` names fails the generation, naming each ([DashNamedProperties]): Jackson names the
 *   getter by its name cut at the dash, so Wow's JSON writes the property under another name than the class reads.
 * - A state, an event, a command or a service route's response with an unwrapped member of a prefix or a suffix whose
 *   type unwraps a member of its own fails the generation, naming each path to one ([NestedUnwrapping]): Wow's JSON
 *   writes the inner member's properties without the outer prefix and reads them with it.
 * - A Kotlin `internal` property (or setter-only `internal set` on a route payload not already refused by
 *   [UnwrittenReads]) that Jackson writes or reads under its `$<module>`-mangled JVM accessor name warns via [warn],
 *   naming the property, wire name, and ways out ([InternalSerializedProperties]).
 * - A declared schema the run applied to nothing is told of by its key ([UnappliedOverrides]): a `<class>#<property>`
 *   key in the module's [schemaOverrides] that is no key of a property the class declares fails the generation, with
 *   the right key where there is one, and warns via [warn] where only an api jar holds it, naming the jar; any other
 *   unused key of the module's own warns via [warn].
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

    @Suppress("LongParameterList")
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
