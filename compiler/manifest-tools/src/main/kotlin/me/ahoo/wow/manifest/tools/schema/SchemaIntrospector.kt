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

import com.fasterxml.classmate.ResolvedType
import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MethodScope
import com.github.victools.jsonschema.generator.Option
import com.github.victools.jsonschema.generator.OptionPreset
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import com.github.victools.jsonschema.generator.SchemaGenerator
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import com.github.victools.jsonschema.generator.SchemaVersion
import com.github.victools.jsonschema.generator.TypeAttributeOverrideV2
import com.github.victools.jsonschema.generator.TypeScope
import com.github.victools.jsonschema.generator.impl.DefinitionKey
import com.github.victools.jsonschema.generator.naming.SchemaDefinitionNamingStrategy
import com.github.victools.jsonschema.module.jackson.JacksonOption
import com.github.victools.jsonschema.module.jakarta.validation.JakartaValidationModule
import com.github.victools.jsonschema.module.jakarta.validation.JakartaValidationOption
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.schemaClassName
import me.ahoo.wow.manifest.tools.codegen.StateViewDefaults
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.probe.DashNamedProperties
import me.ahoo.wow.manifest.tools.probe.PassedOverNames
import me.ahoo.wow.manifest.tools.probe.UnheldEventMembers
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.probe.WrittenModelRefusals
import me.ahoo.wow.manifest.tools.probe.WrittenModels
import me.ahoo.wow.manifest.tools.probe.WrittenSchemaParity
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import tools.jackson.module.kotlin.KotlinModule
import java.lang.reflect.Type

/**
 * Completes a Manifest fragment: fills `$defs` with the JSON Schema 2020-12 of every class the
 * fragment refers to, introspected from the compiled classes [classLoader] loads, and sets each aggregate's state
 * schema fingerprint. Its checks read what Wow's JSON writes and reads from the run's [WrittenModels], each payload
 * walked once a run.
 *
 * - Schemas come from victools' generator with its Jackson module over a Kotlin-aware Jackson mapper, so they follow
 *   what Jackson writes: `@JsonProperty` names (also on a Kotlin constructor parameter, as Jackson reads them),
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
 *   annotations and value type as a field does ([JacksonNames.computed]).
 * - A polymorphic type (`@JsonTypeInfo`) is a definition of the alternatives of the classes Wow's JSON writes its
 *   values as (`anyOf`), each with its discriminator, and the base class's `x-wow-class` ([Polymorphic]): the subtypes
 *   its `@JsonSubTypes` lists, or a Kotlin or Java sealed type's subclasses. One whose classes cannot be known (an
 *   open or abstract class that lists none) fails the generation, naming where it is held and what to declare
 *   ([PolymorphicTypes]).
 * - A type and a property carry their words ([SchemaWords]): `title` is the `@Summary`, `description` the
 *   `@Description`; a command's or an event's description is else the one its fragment entry carries, which the
 *   compiler also reads from the KDoc (.1c).
 * - The body of each system command the fragment lists (`wow.lifecycle.TransferOwner`, `wow.snapshot.RebuildSnapshot`,
 *   `wow.schedule.EnableJob`) is a definition keyed by that full name, introspected from its class (`SYSTEM_BODIES`) like
 *   a command's.
 * - Every type the fragment refers to, and every type referred to more than once, is a definition, written under its
 *   JVM binary name (`a.b.Outer$Inner`; a parameterized one as `a.b.Page(a.b.Item)`, an argument nullable where it is
 *   used followed by `?`, `a.b.Box(java.lang.String?)`), as the fragment's references name it, and keyed by what it is
 *   once all are written ([NeutralSchemaKeys]); a type referred to once is inlined. A nullable reference to a
 *   definition is `anyOf` of `{"type": "null"}` and the reference, and no key names a nullable variant of a type
 *   ([NullableReferences]). A property's list, set, object array or map is no named type: it is written where it is
 *   used, each element or value nullable as its Kotlin type argument is ([TypeArguments]).
 * - A custom serializer is opaque to introspection: [schemaOverrides] gives the schema of such a class, by binary
 *   name, or of such a property, by its declaring class's binary name, `#` and its declared name, and the generation
 *   stops for one until it has it ([SchemaOverrides]). So it does for a value type (a Kotlin value class, a class or
 *   an enumeration with a `@JsonValue` member) wherever it is met as a type of its own, whatever its member writes, an
 *   enumeration's being no scalar, for a value class held as a property the JVM holds as another value than is written
 *   ([ValueClassProperties]), and for a value type unwrapped: Jackson writes its member's value, which the class's own
 *   properties do not describe.
 * - A member's Jakarta Bean Validation constraints become the validation keywords of its schema, as victools' Jakarta
 *   module maps them: `@NotBlank` is `minLength: 1`, `@Positive` is `exclusiveMinimum: 0`, `@Size` is
 *   `minLength`/`maxLength` (`minItems`/`maxItems` on a collection), `@Min`/`@Max` and `@DecimalMin`/`@DecimalMax` the
 *   bounds, `@Pattern` the `pattern`, `@Email` the `email` format. They do not decide requiredness or nullability,
 *   which follow what Wow's JSON reads: a `@NotNull` makes neither a nullable Kotlin type nor a Java reference
 *   required or never null.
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
 */
internal class SchemaIntrospector(
    private val classLoader: ClassLoader,
    private val schemaOverrides: Map<String, String> = emptyMap(),
    private val models: WrittenModels,
    /** Told what the build could not check and so did not refuse: a state's class no snapshot probe round-trips. */
    private val warn: (String) -> Unit = {},
) {
    private val mapper: JsonMapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

    fun complete(fragment: Manifest): Manifest {
        val declaredOverrides = SchemaOverrideResources.resolve(classLoader, schemaOverrides, mapper)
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
        // Refuse unsupported contract shapes, verify query/unwrapping/value-class/read rules before generating schemas.
        verifyContractTypes(fragment, types, states, events, commands, responses, requests, declaredOverrides.keys)
        val queryKeywords = QueryFieldKeywords(states.toSet())
        val overrides = SchemaOverrides(declaredOverrides, mapper)
        val anyGetters = AnyGetterValues(queryKeywords, overrides)
        val marks = WriteOnlyMarks()
        val leftOut = UnwrappedMembers.leftOutOf(responses, states + events + commands + requests, models)
        val generator = generator(queryKeywords, overrides, anyGetters, marks, leftOut, declaredOverrides.keys)
        val generated = generated(generator, types, overrides, fragment.defs.keys)
        // No sensitive value among an any-getter's entries, under keys no schema declares (#7771).
        anyGetters.requireUnsensitive { key, type ->
            generated(generator, mapOf(key to type), overrides, fragment.defs.keys)
        }
        // Once every class is described, an any-getter's values among them, what would answer a value its author hid.
        requireHiddenUnanswered(marks, aggregates)
        val normalized = NeutralSchemaKeys.rewrite(fragment, generated, ::loadOrNull)
        val defs = normalized.defs
        verifyGeneratedDefs(normalized, defs)
        // Closed-world refusal of unclassed shapes, #7959 round-trip checks, and schema-vs-WrittenModel parity (#7812).
        WrittenModelRefusals.requireSupported(
            all = types.values + states,
            statesAndEvents = states + events,
            commands = commands,
            responses = responses,
            requests = requests,
            declared = declaredOverrides.keys,
            models = models,
        )
        val writtenRoots = writtenRootsOf(normalized, defs)
        WrittenSchemaParity.require(writtenRoots, defs, declaredOverrides.keys, models)
        return normalized.copyWith(
            contexts =
            normalized.contexts.map { context ->
                context.copyWith(
                    aggregates =
                    context.aggregates.map { aggregate ->
                        val stateType = stateClassOf(aggregate.state.schema, defs)
                        val fingerprint = fingerprint(stateType)
                        aggregate.copyWith(state = aggregate.state.copyWith(fingerprint = fingerprint))
                    },
                )
            },
        ).copyWith(defs = (defs + queryIndexes(normalized, queryKeywords, defs)).toSortedMap())
    }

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

    /** Neutral `$defs` key to JVM class for every state, event, command and route response in [manifest]. */
    private fun writtenRootsOf(manifest: Manifest, defs: Map<String, Any?>): Map<String, Class<*>> = buildMap {
        fun record(ref: String) {
            if (!Manifest.isSchemaRef(ref)) return
            val key = Manifest.schemaKey(ref)
            val binary = schemaClassName(ref, defs) ?: return
            loadOrNull(binary)?.let { putIfAbsent(key, it) }
        }
        manifest.contexts.forEach { context ->
            context.aggregates.forEach { aggregate ->
                record(aggregate.state.schema)
                aggregate.events.forEach { record(it.schema) }
                aggregate.commands.forEach { record(it.schema) }
            }
            context.commands.forEach { record(it.schema) }
            context.routes.mapNotNull { it.response }.flatMap(Manifest::refsOf).forEach(::record)
        }
    }

    private fun stateClassOf(schemaRef: String, defs: Map<String, Any?>): Class<*> {
        val binary = schemaClassName(schemaRef, defs) ?: Manifest.schemaKey(schemaRef)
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
        queryKeywords: QueryFieldKeywords,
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
                    queryKeywords.propertyIndexes(state),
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

    /**
     * The schemas [generator] writes of [types], of any `#/$defs/<class>` referenced by applied [overrides], and of
     * the types they refer to: each of [types] under its key, or under its definition's where the generator defines
     * it, the others under their definitions' keys.
     */
    private fun generated(
        generator: SchemaGenerator,
        types: Map<String, Type>,
        overrides: SchemaOverrides,
        existingDefs: Set<String>,
    ): Map<String, Map<String, Any?>> {
        overrides.clearReferencedDefinitions()
        val builder = generator.buildMultipleSchemaDefinitions()
        val references = LinkedHashMap<String, ObjectNode>(types.size)
        types.forEach { (key, type) -> references[key] = builder.createSchemaReference(type) }
        // Keep #/$defs/<class> targets referenced by applied schemaOverrides in $defs so single-use targets are not
        // inlined away and override $refs do not dangle.
        val seen = HashSet<String>(references.keys).apply { addAll(existingDefs) }
        while (true) {
            val pending = overrides.drainReferencedDefinitions().filter { it !in seen }
            if (pending.isEmpty()) break
            for (key in pending) {
                seen += key
                loadOrNull(key)?.let { type -> references[key] = builder.createSchemaReference(type) }
            }
        }
        val definitions = builder.collectDefinitions(DEFS)
        // A type referred to only by the fragment is inlined into its reference: it becomes the definition.
        val defined = definitions.properties().associate { it.key to it.value }
        val inlined = references.filterKeys { !definitions.has(it) }
        val restored = TypeArguments.restored((defined + inlined).mapValues { (_, schema) -> schemaMap(schema) })
        return NullableReferences.respelled(restored).mapValues { (_, schema) -> SchemaWords.inPlace(schema) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun schemaMap(schema: Any): Map<String, Any?> =
        mapper.convertValue(schema, Map::class.java) as Map<String, Any?>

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
        types: Map<String, Class<*>>,
        states: List<Class<*>>,
        events: List<Class<*>>,
        commands: List<Class<*>>,
        responses: List<Class<*>>,
        requests: List<Class<*>>,
        declaredOverrides: Set<String>,
    ) {
        val all = types.values + states
        val payloads = states + events + commands + responses
        WrittenModelRefusals.requireEarly(all = all, declared = declaredOverrides, models = models)
        // A dash-named Kotlin property is written under its getter's name cut at the dash: its own cause, ahead of
        // the reads it leaves unwritten (#9077). A class only a route reads, as its request, is read by its own names.
        val requestSet = requests.toSet()
        DashNamedProperties.refuse(all.filterNot { it in requestSet && it !in payloads }, models)
        val held = all.distinct().flatMap(StoredQueryTypes::of)
        check(held.isEmpty()) { StoredQueryTypes.problem(held) }
        val rewritten = NestedUnwrapping.problems(payloads)
        check(rewritten.isEmpty()) { NestedUnwrapping.problem(rewritten) }
        val unread = ParameterMarks.problems(payloads)
        check(unread.isEmpty()) { ParameterMarks.problem(unread) }
        UnsignedValueClasses.refuse(payloads)
        UnreadValueClasses.refuse(states + events, commands + requests, responses, models)
        val uncarried = CommandBodyProperties.problems(fragment, types)
        check(uncarried.isEmpty()) { CommandBodyProperties.problem(uncarried) }
        val unwritten = UnwrittenReads.problems(fragment, types, models)
        check(unwritten.isEmpty()) { UnwrittenReads.problem(unwritten) }
        // A class a state and an event both hold is told once.
        val told = HashSet<String>()
        val warnOnce = { warning: String -> if (told.add(warning)) warn(warning) }
        // A state's member a sourcing function can assign that Wow's JSON does not write and read back (#9181).
        val unheld = UnheldStateMembers.problems(fragment, types, models, warnOnce)
        check(unheld.isEmpty()) { UnheldStateMembers.problem(unheld) }
        // An event's member that Wow's JSON does not write and read back (#9188, #9839, #10001).
        val unheldEvents = UnheldEventMembers.problems(fragment, types, models, warnOnce)
        check(unheldEvents.isEmpty()) { UnheldEventMembers.problem(unheldEvents) }
        // A name that the Manifest says an event or a command reads, which Jackson passes over (#10338).
        PassedOverNames.refuse(fragment, types, models)
        val unknowable = PolymorphicTypes.problems(all, declaredOverrides)
        check(unknowable.isEmpty()) { PolymorphicTypes.problem(unknowable) }
        val reshaped = FormatShapes.problems(all, declaredOverrides)
        check(reshaped.isEmpty()) { FormatShapes.problem(reshaped) }
        requireFinalEnumHandlerKeys(fragment, types)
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

    private fun generator(
        queryKeywords: QueryFieldKeywords,
        overrides: SchemaOverrides,
        anyGetters: AnyGetterValues,
        marks: WriteOnlyMarks,
        leftOut: Set<String>,
        declaredOverrides: Set<String>,
    ): SchemaGenerator {
        val builder = SchemaGeneratorConfigBuilder(mapper, SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON)
        // A reference Wow's JSON writes as its referent is described as it, ahead of every other target.
        ReferenceTypes.applyTo(builder, overrides)
        // A polymorphic type is [PolymorphicTypes]'s, as a property and as a definition, ahead of the Jackson module's.
        PolymorphicTypes.applyTo(builder, declaredOverrides, WireFormats::classOf)
        // Ahead of the Jackson module's enumerations by their @JsonValue values, which would call one whose value is no
        // scalar a string ([SchemaOverrides.enums]).
        builder.forTypesInGeneral().withCustomDefinitionProvider(overrides.enums)
        // A type argument nullable where the type is used is a definition apart ([TypeArguments]).
        builder.forFields().withTargetTypeOverridesResolver { TypeArguments.declared(it) }
        builder.forMethods().withTargetTypeOverridesResolver { TypeArguments.declared(it) }
        // Wow's own words of a type and of a property, ahead of the Jackson module's.
        SchemaWords.applyTo(builder)
        // No RESPECT_JSONPROPERTY_REQUIRED: Jackson holds `required` for a creator's property alone ([Requiredness]).
        val names = JacksonNames(
            anyGetters,
            marks,
            leftOut,
            JacksonOption.FLATTENED_ENUMS_FROM_JSONVALUE,
            JacksonOption.FLATTENED_ENUMS_FROM_JSONPROPERTY,
        )
        builder
            .with(names)
            // The argument-free methods are the candidates of the computed properties ([JacksonNames.computed]),
            // which keeps those Jackson writes, each named as a property, `total` of `getTotal()`, not as a method.
            .with(
                Option.MAP_VALUES_AS_ADDITIONAL_PROPERTIES,
                Option.GETTER_METHODS,
                Option.NONSTATIC_NONVOID_NONGETTER_METHODS,
                Option.FIELDS_DERIVED_FROM_ARGUMENTFREE_METHODS,
            )
        builder.forTypesInGeneral()
            .withDefinitionNamingStrategy(BinaryNames)
            .withCustomDefinitionProvider(overrides.types)
            .withCustomDefinitionProvider(TypeArguments.definitionsOf(overrides::declares))
            .withTypeAttributeOverride(queryKeywords)
            .withTypeAttributeOverride(WireFormats)
        // A platform value class is the scalar Wow's JSON writes it as ([WireTypes.SCALARS]): after a declared schema,
        // ahead of the generator's own simple types, which the options add when the configuration is built.
        builder.with(WireTypes.module())
        // Whether a value takes null, and whether a body may leave it out, as Wow's JSON reads it (#7706, #7728).
        val requiredness = Requiredness(models)
        builder.forFields()
            .withIgnoreCheck(WrittenSchemaParity::excludedByJackson)
            .withRequiredCheck(requiredness::required)
            .withNullableCheck(requiredness::takesNull)
            .withDefaultResolver(StateViewDefaults::jsonPropertyDefault)
            // A declared property is the whole property, ahead of its list's or map's ([SchemaOverrides]).
            .withCustomDefinitionProvider(overrides.members<FieldScope>())
            .withCustomDefinitionProvider(TypeArguments.Containers.of<FieldScope>(overrides::declares))
            .withCustomDefinitionProvider(WireTypes.kotlinValues<FieldScope>())
            .withInstanceAttributeOverride { a, field, _ -> queryKeywords.overrideMemberAttributes(a, field) }
        // A method-backed property is read-only unless Wow's JSON reads it back (e.g. a @JsonCreator, closed-range
        // mix-in, or setter, #8048). Computed properties are required unless nullable; writable ones follow Jackson.
        builder.forMethods()
            .withReadOnlyCheck(requiredness::readOnly)
            .withRequiredCheck(requiredness::required)
            .withNullableCheck(requiredness::takesNull)
            .withDefaultResolver(StateViewDefaults::jsonPropertyDefault)
            .withCustomDefinitionProvider(overrides.members<MethodScope>())
            .withCustomDefinitionProvider(TypeArguments.Containers.of<MethodScope>(overrides::declares))
            .withCustomDefinitionProvider(WireTypes.kotlinValues<MethodScope>())
            .withInstanceAttributeOverride { a, method, _ -> queryKeywords.overrideMemberAttributes(a, method) }
        // The Jakarta constraints as validation keywords (`@NotBlank` is `minLength: 1`, `@Positive` `exclusiveMinimum:
        // 0`, `@Size`, `@Min`, `@Max`, `@Pattern`, `@Email`, ...), applied after the checks above: a member's
        // requiredness and nullability stay what those say Wow's JSON reads, which the module's own checks, asked
        // after them, do not override.
        builder.with(JakartaValidationModule(JakartaValidationOption.INCLUDE_PATTERN_EXPRESSIONS))
        // A type id found where Jackson finds it, an interface's superinterfaces among the places ([TypeIdContext]).
        val config = builder.build()
        return SchemaGenerator(config, TypeIdContext(config))
    }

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

    /**
     * What a plain JSON type does not say of a value ([WireTypes]): its `format` (`int32`, `int64`, `decimal`,
     * `date-time`, ...), `uniqueItems` for a set, and `x-wow-class`, the binary name of a class the type and the format
     * do not name (an application's class, an enumeration, a platform value class such as an `OffsetDateTime`). The wire
     * keeps numbers and ISO-8601 strings; a client reads `int64`, `bigint` and `decimal` from their text.
     */
    private object WireFormats : TypeAttributeOverrideV2 {
        override fun overrideTypeAttributes(
            attributes: ObjectNode,
            scope: TypeScope,
            context: SchemaGenerationContext
        ) {
            // A nullable argument's value is written with its own type's attributes ([TypeArguments]).
            if (TypeArguments.nullableValue(scope.type) != null) return
            val type = scope.type.erasedType
            WireTypes.FORMATS[type]?.let { format ->
                if (!attributes.has(WireTypes.FORMAT)) {
                    attributes.put(WireTypes.FORMAT, format)
                }
            }
            // An unsigned number's range, narrower than its format's (#7679).
            WireTypes.BOUNDS[type]?.let { WireTypes.putBounds(attributes, it) }
            if (Set::class.java.isAssignableFrom(type)) {
                attributes.put(WireTypes.UNIQUE_ITEMS, true)
            }
            if (WireTypes.isNamed(type)) {
                attributes.put(WireTypes.CLASS_KEYWORD, classOf(scope.type))
            }
        }

        fun classOf(type: ResolvedType): String =
            WireTypes.binaryName(type.erasedType) + type.typeParameters.let { parameters ->
                if (parameters.isEmpty()) "" else parameters.joinToString(",", "(", ")") { BinaryNames.name(it) }
            }
    }

    /** Definitions keyed by the JVM binary name of their type, so the fragment's references find them. */
    private object BinaryNames : SchemaDefinitionNamingStrategy {
        override fun getDefinitionNameForKey(key: DefinitionKey, context: SchemaGenerationContext): String =
            TypeArguments.generatorKey(name(key.type))

        /** The key of a nullable variant of a definition, which never reaches the Manifest ([NullableReferences]). */
        override fun adjustNullableName(key: DefinitionKey, definitionName: String, context: SchemaGenerationContext) =
            NullableReferences.variantName(definitionName)

        /** The key of [type]: its binary name, with its arguments' keys, a nullable one followed by `?`. */
        fun name(type: ResolvedType): String = TypeArguments.nullableValue(type)?.let { name(it) + "?" }
            ?: (
                type.erasedType.name + type.typeParameters.let { parameters ->
                    if (parameters.isEmpty()) "" else parameters.joinToString(",", "(", ")") { name(it) }
                }
                )
    }

    internal companion object {
        /**
         * The revision of the rules this generator writes schemas by. Committed baselines record it beside `line`
         * ([Baseline.GENERATOR_REVISION]), so a later Wow release that changes how schemas are generated bumps this
         * number and the gate reports the generator-revision change instead of false breaking changes (#8551).
         */
        const val REVISION: Int = 2

        /** The earliest one still compared with this, as each later one only says more: 2 how Jackson reads a class ([JsonReading.SINCE]). */
        const val COMPARED_SINCE: Int = 1

        private const val DEFS = "\$defs"

        /** The body classes of the system commands a fragment may list, by their full names. */
        private val SYSTEM_BODIES: Map<String, Class<*>> = SystemCommandGroups.LISTED_BY_A_CONTRACT.commands
    }
}
