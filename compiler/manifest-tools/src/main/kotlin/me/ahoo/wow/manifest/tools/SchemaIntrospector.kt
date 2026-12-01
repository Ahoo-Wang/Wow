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

package me.ahoo.wow.manifest.tools

import com.fasterxml.classmate.ResolvedType
import com.fasterxml.jackson.annotation.JsonProperty
import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2
import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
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
import com.github.victools.jsonschema.module.jackson.JacksonSchemaModule
import com.github.victools.jsonschema.module.jakarta.validation.JakartaValidationModule
import com.github.victools.jsonschema.module.jakarta.validation.JakartaValidationOption
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandRoutes
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.spi.SystemCommandGroups
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.annotation.JsonAppend
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.introspect.POJOPropertyBuilder
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor
import tools.jackson.databind.node.ObjectNode
import tools.jackson.module.kotlin.KotlinModule
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KParameter
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.kotlinProperty

/**
 * Completes a Manifest fragment: fills `$defs` with the JSON Schema 2020-12 of every class the
 * fragment refers to, introspected from the compiled classes [classLoader] loads, and sets each aggregate's state
 * schema fingerprint.
 *
 * - Schemas come from victools' generator with its Jackson module over a Kotlin-aware Jackson mapper, so they follow
 *   what Jackson writes: `@JsonProperty` names (also on a Kotlin constructor parameter, as Jackson reads them),
 *   `@JsonNaming`, `@JsonIgnore`, `@JsonValue` and `@JsonProperty` enums. A Kotlin property accepts null when its
 *   type is nullable, and is required when it is not and no reader can leave it out: a constructor parameter without
 *   a default, or a property of the class body (a state's `var name: String = ""`), which Jackson always writes. A
 *   nullable property, and a constructor parameter with a default, are optional.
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
 * - Every type the fragment refers to, and every type referred to more than once, is a definition keyed by its JVM
 *   binary name (`a.b.Outer$Inner`; a parameterized one as `a.b.Page(a.b.Item)`, an argument nullable where it is
 *   used followed by `?`, `a.b.Box(java.lang.String?)`), the key the fragment's references use; a type referred to
 *   once is inlined. A nullable reference to a definition is `anyOf` of `{"type": "null"}` and the reference, and no
 *   key names a nullable variant of a type ([NullableReferences]). A property's list, set, object array or map is no named type: it is written where it is used,
 *   each element or value nullable as its Kotlin type argument is ([TypeArguments]).
 * - A custom serializer is opaque to introspection: [schemaOverrides] gives the schema of such a class, by binary
 *   name, or of such a property, by its declaring class's binary name, `#` and its declared name, and the generation
 *   stops for one until it has it ([SchemaOverrides]).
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
 * - An event or a state that holds a type of Wow's query protocol, anywhere in what Wow writes of it, fails the
 *   generation, naming each path to one ([StoredQueryTypes]): Wow's JSON does not read them back from a store. A
 *   command or a query holds them freely.
 * - A state, an event or a command that holds a `@Sensitive` value under a property name no query path can name (a
 *   nested class's `WRAPPER_OBJECT` type id, `Shape$Pin`) fails the generation, naming each path to one
 *   ([UnmaskableSensitives]): Wow masks by query path, so every masked read of it would fail. So does one that holds a
 *   recursive type whose values hold a `@Sensitive` value, naming the cycle: no path reaches a value below the
 *   recursion, which a masked read would answer raw.
 * - A state, an event, a command or a service route's response with an unwrapped member of a prefix or a suffix whose
 *   type unwraps a member of its own fails the generation, naming each path to one ([NestedUnwrapping]): Wow's JSON
 *   writes the inner member's properties without the outer prefix and reads them with it.
 */
internal class SchemaIntrospector(
    private val classLoader: ClassLoader,
    private val schemaOverrides: Map<String, String> = emptyMap(),
) {
    private val mapper: JsonMapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

    fun complete(fragment: Manifest): Manifest {
        val aggregates = fragment.contexts.flatMap { it.aggregates }
        val types = fragment.unresolvedSchemaRefs.map(Manifest::schemaKey)
            .filterNot { it.startsWith(CommandRoutes.SYSTEM_SEGMENT_PREFIX) }.associateWith(::load) +
            systemBodies(fragment)
        val states = aggregates.map { load(Manifest.schemaKey(it.state.schema)) }
        // An event or a state stores no type of the query protocol, which Wow's JSON would not read back.
        val events = aggregates.flatMap { it.events }.mapNotNull { types[Manifest.schemaKey(it.schema)] }
        val held = (events + states).distinct().flatMap(StoredQueryTypes::of)
        check(held.isEmpty()) { StoredQueryTypes.problem(held) }
        // What Wow stores or sends of a state, an event or a command reads back as it is written ([NestedUnwrapping]).
        val commands = (fragment.contexts.flatMap { it.commands } + aggregates.flatMap { it.commands })
            .mapNotNull { types[Manifest.schemaKey(it.schema)] }
        // A service route's response is written by Jackson too; its request is read, as its schema describes it.
        val responses = fragment.contexts.flatMap { it.routes }.mapNotNull { it.response }.flatMap(Manifest::refsOf)
            .filter(Manifest::isSchemaRef).mapNotNull { types[Manifest.schemaKey(it)] }
        val rewritten = NestedUnwrapping.problems(states + events + commands + responses)
        check(rewritten.isEmpty()) { NestedUnwrapping.problem(rewritten) }
        // A Jackson annotation on a value class's constructor parameter alone is one Jackson does not read (#7681).
        val unread = ParameterMarks.problems(states + events + commands + responses)
        check(unread.isEmpty()) { ParameterMarks.problem(unread) }
        // A value class over an unsigned number is written as its signed carrier (#7724), whatever an override says.
        UnsignedValueClasses.refuse(states + events + commands + responses)
        // Wow reads a command's aggregate id and its time from its body as Wow's JSON writes and reads it.
        val uncarried = CommandBodyProperties.problems(fragment, types)
        check(uncarried.isEmpty()) { CommandBodyProperties.problem(uncarried) }
        // A command's class reads only what the body a node writes holds, an event's only what Wow's JSON writes.
        val unwritten = UnwrittenReads.problems(fragment, types)
        check(unwritten.isEmpty()) { UnwrittenReads.problem(unwritten) }
        // A polymorphic type is described as what Wow's JSON writes of it, or the build says what to declare.
        val unknowable = PolymorphicTypes.problems(types.values + states, schemaOverrides.keys)
        check(unknowable.isEmpty()) { PolymorphicTypes.problem(unknowable) }
        // A value is written as its schema describes it, or the build names the @JsonFormat that writes it otherwise.
        val reshaped = FormatShapes.problems(types.values + states, schemaOverrides.keys)
        check(reshaped.isEmpty()) { FormatShapes.problem(reshaped) }
        val queryKeywords = QueryFieldKeywords(states.toSet())
        val builder = generator(queryKeywords).buildMultipleSchemaDefinitions()
        val references = types.mapValues { (_, type) -> builder.createSchemaReference(type) }
        val definitions = builder.collectDefinitions(DEFS)
        // A type referred to only by the fragment is inlined into its reference: it becomes the definition.
        val defined = definitions.properties().associate { it.key to it.value }
        val inlined = references.filterKeys { !definitions.has(it) }
        val restored = TypeArguments.restored((defined + inlined).mapValues { (_, schema) -> schemaMap(schema) })
        val generated = NullableReferences.respelled(restored).mapValues { (_, schema) -> SchemaWords.inPlace(schema) }
        val defs = fragment.defs + described(generated, aggregates)
        // A sensitive value is under names a query path can take, or every masked read of its payload would refuse it.
        val unmaskable = UnmaskableSensitives.problems(fragment.contexts, defs)
        check(unmaskable.isEmpty()) { UnmaskableSensitives.problem(unmaskable) }
        // Nor below a recursive reference, which no path reaches.
        val recursive = UnmaskableSensitives.recursions(fragment.contexts, defs)
        check(recursive.isEmpty()) { UnmaskableSensitives.recursionProblem(recursive) }
        // A walk follows a $ref of #/$defs/<key> alone: any other reference, wherever it sits, is refused (#7691).
        requireFollowed(defs)
        // A write-only property is removed by its name: where that would not be decided, refused (#7711).
        UnmaskableSensitives.requireRemovable(fragment.contexts, defs)
        // Nor in a shape no read masks as strings ([me.ahoo.wow.manifest.SensitiveSchemas], which the reader asks too).
        val unmasked = UnmaskableSensitives.unmasked(fragment.contexts, defs)
        check(unmasked.isEmpty()) { UnmaskableSensitives.unmaskedProblem(unmasked) }
        // An alias names one field of each payload, or the reader refuses the payload's schema.
        val aliases = QueryAliasPlaces.problems(fragment.contexts, defs)
        check(aliases.isEmpty()) { QueryAliasPlaces.problem(aliases) }
        return fragment.copyWith(
            contexts =
            fragment.contexts.map { context ->
                context.copyWith(
                    aggregates =
                    context.aggregates.map { aggregate ->
                        val stateType = load(Manifest.schemaKey(aggregate.state.schema))
                        val fingerprint = fingerprint(stateType)
                        aggregate.copyWith(state = aggregate.state.copyWith(fingerprint = fingerprint))
                    },
                )
            },
        ).copyWith(defs = (defs + queryIndexes(fragment, queryKeywords, defs)).toSortedMap())
    }

    /** The classes of the system commands [fragment] lists, by their full names, that its defs do not hold. */
    private fun systemBodies(fragment: Manifest): Map<String, Class<*>> =
        fragment.contexts.flatMap { context -> context.commands + context.aggregates.flatMap { it.commands } }
            .filter { it.system }.map { Manifest.schemaKey(it.schema) }.distinct().filter { it !in fragment.defs }
            .mapNotNull { name -> SYSTEM_BODIES[name]?.let { name to it } }.toMap()

    /**
     * The [generated] schemas, each command's and event's described as its entry of [aggregates] says: the compiler
     * read that description from the class's KDoc too, which introspection cannot see.
     */
    private fun described(
        generated: Map<String, Map<String, Any?>>,
        aggregates: List<AggregateManifest>,
    ): Map<String, Any?> {
        val descriptions = aggregates.flatMap { aggregate ->
            aggregate.commands.map { it.schema to it.description } + aggregate.events.map { it.schema to it.description }
        }.mapNotNull { (ref, description) -> description?.let { Manifest.schemaKey(ref) to it } }.toMap()
        return generated.mapValues { (key, schema) ->
            descriptions[key]?.let { SchemaWords.entryDescription(schema, it) } ?: schema
        }
    }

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
                val state = load(key)
                val indexes = QueryIndexes.of(
                    aggregate.name,
                    state,
                    queryKeywords.propertyIndexes(state),
                    defs,
                    aggregate.access.map { it.name },
                )
                if (indexes.isEmpty()) return@mapNotNull null
                val owner = "${context.name}.${aggregate.name}"
                indexed.put(key, owner)?.let { other ->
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

    @Suppress("UNCHECKED_CAST")
    private fun schemaMap(schema: Any): Map<String, Any?> =
        mapper.convertValue(schema, Map::class.java) as Map<String, Any?>

    private fun load(binaryName: String): Class<*> = Class.forName(binaryName, false, classLoader)

    /** The fingerprint of [stateType]'s JSON, as a snapshot of it carries. */
    private fun fingerprint(stateType: Class<*>): String = StateJson.fingerprint(stateType)

    private fun generator(queryKeywords: QueryFieldKeywords): SchemaGenerator {
        val builder = SchemaGeneratorConfigBuilder(mapper, SchemaVersion.DRAFT_2020_12, OptionPreset.PLAIN_JSON)
        val overrides = SchemaOverrides(schemaOverrides.mapValues { (key, schema) -> parse(key, schema) }, mapper)
        val polymorphic = Polymorphic(schemaOverrides.keys)
        // A polymorphic property is its type's definition ([Polymorphic]), not alternatives the generator writes per
        // property, which name no base class: ahead of the Jackson module's own resolution.
        builder.forFields().withTargetTypeOverridesResolver { polymorphic.declared(it) }
        builder.forMethods().withTargetTypeOverridesResolver { polymorphic.declared(it) }
        // Ahead of the Jackson module's subtype definitions, which would take a sealed type of a type id for a subtype
        // of its own: its alternatives are [Polymorphic]'s.
        builder.forTypesInGeneral().withCustomDefinitionProvider(polymorphic)
        // A type argument nullable where the type is used is a definition apart ([TypeArguments]).
        builder.forFields().withTargetTypeOverridesResolver { TypeArguments.declared(it) }
        builder.forMethods().withTargetTypeOverridesResolver { TypeArguments.declared(it) }
        // Wow's own words of a type and of a property, ahead of the Jackson module's.
        SchemaWords.applyTo(builder)
        val names = JacksonNames(
            JacksonOption.RESPECT_JSONPROPERTY_REQUIRED,
            JacksonOption.FLATTENED_ENUMS_FROM_JSONVALUE,
            JacksonOption.FLATTENED_ENUMS_FROM_JSONPROPERTY,
        )
        builder
            .with(names)
            // The argument-free methods are the candidates of the computed properties ([JacksonNames.computed]),
            // which keeps those Jackson writes, each named as a property, `total` of `getTotal()`, not as a method.
            .with(
                Option.MAP_VALUES_AS_ADDITIONAL_PROPERTIES,
                Option.NONSTATIC_NONVOID_NONGETTER_METHODS,
                Option.FIELDS_DERIVED_FROM_ARGUMENTFREE_METHODS,
            )
        builder.forTypesInGeneral()
            .withDefinitionNamingStrategy(BinaryNames)
            .withCustomDefinitionProvider(overrides.types)
            .withCustomDefinitionProvider(TypeArguments)
            .withTypeAttributeOverride(queryKeywords)
            .withTypeAttributeOverride(WireFormats)
        // A platform value class is the scalar Wow's JSON writes it as ([WireTypes.SCALARS]): after a declared schema,
        // ahead of the generator's own simple types, which the options add when the configuration is built.
        builder.with(WireTypes.module())
        // Whether a value takes null, and whether a body may leave it out, as Wow's JSON reads it (#7706).
        builder.forFields()
            .withRequiredCheck(names::required)
            .withNullableCheck(names::takesNull)
            // A declared property is the whole property, ahead of its list's or map's ([SchemaOverrides]).
            .withCustomDefinitionProvider(overrides.members<FieldScope>())
            .withCustomDefinitionProvider(TypeArguments.Containers.of<FieldScope>())
            .withCustomDefinitionProvider(WireTypes.kotlinValues<FieldScope>())
            .withInstanceAttributeOverride { attributes, field, _ ->
                queryKeywords.overrideMemberAttributes(
                    attributes,
                    field
                )
            }
        // A computed property is read-only: Jackson writes it, and nothing reads it back. It is always written, so it is
        // required unless its Kotlin type is nullable.
        builder.forMethods()
            .withReadOnlyCheck { true }
            .withRequiredCheck { KotlinMembers.typeOf(it)?.isMarkedNullable == false }
            .withNullableCheck(names::takesNull)
            .withCustomDefinitionProvider(overrides.members<MethodScope>())
            .withCustomDefinitionProvider(TypeArguments.Containers.of<MethodScope>())
            .withCustomDefinitionProvider(WireTypes.kotlinValues<MethodScope>())
            .withInstanceAttributeOverride { attributes, method, _ ->
                queryKeywords.overrideMemberAttributes(
                    attributes,
                    method
                )
            }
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

    private fun parse(type: String, schema: String): ObjectNode {
        val node = mapper.readTree(schema)
        require(node is ObjectNode) { "The schema override of $type is not a JSON object: $schema" }
        val other = otherThanSchemaIn(schemaMap(node), "")
        require(other == null) {
            "The schema override of $type holds $other where Wow's reader takes a schema object: write {} for true " +
                "(any value) and {\"not\": {}} for false (no value)."
        }
        return node
    }

    /**
     * The first place of [schema] where Wow's reader takes a schema object and the override holds another value, a
     * boolean schema say, with that value (`properties.note (true)`); null when it holds none. The reader takes one for
     * a property, a member of the lists of schemas ([SchemaShapes.BRANCHES]) and what it reads below them and the
     * contained schemas ([SchemaShapes.CONTAINED]); a map's values may be `true` or `false`. It looks further than the
     * reader reads: below a `writeOnly` property, a property whose name is no query path segment, and the keywords a
     * `type` excludes, which the reader leaves unread. That is a refusal too many there, never one too few.
     */
    private fun otherThanSchemaIn(schema: Map<*, *>, place: String): String? {
        val properties = (schema[SchemaShapes.PROPERTIES] as? Map<*, *>).orEmpty()
            .map { (name, child) -> "${place}properties.$name" to child }
        val members = SchemaShapes.BRANCHES.flatMap { keyword ->
            (schema[keyword] as? List<*>).orEmpty().mapIndexed { index, child -> "$place$keyword[$index]" to child }
        }
        val contained = SchemaShapes.CONTAINED.keys.map { "$place$it" to schema[it] }.filter { it.second is Map<*, *> }
        return (properties + members).firstOrNull { it.second !is Map<*, *> }?.let { (at, value) -> "$at ($value)" }
            ?: (properties + members + contained).firstNotNullOfOrNull { (at, child) ->
                otherThanSchemaIn(child as Map<*, *>, "$at.")
            }
    }

    /**
     * The Jackson module, also taking a property's name from Jackson's own view of the bean, keeping, of the
     * methods, the getters of the computed properties ([computed]), and naming an unwrapped member's properties as
     * Jackson writes them ([UnwrappedMembers]).
     */
    private class JacksonNames(vararg options: JacksonOption) : JacksonSchemaModule(*options) {
        override fun applyToConfigBuilder(builder: SchemaGeneratorConfigBuilder) {
            // A class's unwrapped members with their names as Jackson writes them, ahead of the module's own.
            builder.forTypesInGeneral().withCustomDefinitionProvider(UnwrappedMembers(builder.forTypesInGeneral()))
            super.applyToConfigBuilder(builder)
            builder.forMethods().withIgnoreCheck { computed(it) == null }
            // A write-only mark wherever Jackson reads it, a constructor's parameter or a setter among the places,
            // not only on the field or the getter the module reads: no read answers such a property.
            builder.forFields().withWriteOnlyCheck(::writeOnly)
            builder.forTypesInGeneral().withTypeAttributeOverride { attributes, scope, _ ->
                if (attributes.has(SchemaShapes.PROPERTIES) && writesMore(scope.type)) {
                    attributes.put(SchemaShapes.ADDITIONAL_PROPERTIES, true)
                }
            }
        }

        /**
         * Whether Jackson writes more of [type] than its properties: the entries of an any-getter's map
         * (`@JsonAnyGetter`, on a method or a property's getter) beside them, or the attributes and virtual properties
         * of `@JsonAppend`, which a writer supplies. Such a class's schema allows additional properties of any value
         * (`additionalProperties: true`): Wow reads a class's schema without it as closed (`ManifestSchemaReader` of
         * `wow-query`), which a masked read answers only the properties of, while JSON Schema reads it as it reads
         * their absence, so the compatibility gate sees no change.
         */
        private fun writesMore(type: ResolvedType): Boolean {
            val description = getBeanDescriptionForClass(type)
            return description.findAnyGetter() != null || description.classInfo.hasAnnotation(JsonAppend::class.java)
        }

        /** The names of the properties Wow's JSON writes of each class ([StateJson.mapper]), by class. */
        private val written = ConcurrentHashMap<Class<*>, Set<String>>()

        /**
         * The property Jackson writes by [method], a getter with no field behind it: a computed property, such as a
         * Kotlin `val total: Int get() = ...`, which a snapshot of the state holds. Null for any other method: a
         * function, a getter Jackson ignores (`@get:JsonIgnore`), the getter of a field, and a getter Wow's JSON
         * does not write, of a class it writes with a serializer of its own (an `AggregateRef`'s `isAssigned`).
         */
        fun computed(method: MethodScope): BeanPropertyDefinition? {
            // A getter takes no argument, so a function of arguments is no property's; nor is a static method, which
            // the generator does not offer. A computed container's items are no member of their own: [Containers]
            // writes the container whole, its items referring to their type, so no item scope is offered.
            val raw = method.rawMember
            if (raw.parameterCount != 0) return null
            // The property Jackson writes by a getter of the method's name, of the declaring type or a supertype,
            // and not by that very method: a class Kotlin compiles in its default mode (`-jvm-default=enable`)
            // repeats each default getter of its interfaces as a bridge, which the generator offers and Jackson
            // skips for the interface's getter.
            val property = getBeanDescriptionForClass(method.declaringType).findProperties()
                .firstOrNull { it.getter?.name == raw.name } ?: return null
            val declaring = method.declaringType.erasedType
            val backed = generateSequence(declaring) { it.superclass }.any { type ->
                type.declaredFields.any { it.name == property.internalName && !Modifier.isStatic(it.modifiers) }
            }
            val writes = property.name in written.computeIfAbsent(declaring, ::writtenNames)
            return property.takeIf { !backed && writes }
        }

        /** The names of the properties Wow's JSON writes of [type]: none when it does not write it as an object. */
        private fun writtenNames(type: Class<*>): Set<String> {
            val names = linkedSetOf<String>()
            StateJson.mapper.acceptJsonFormatVisitor(
                type,
                object : JsonFormatVisitorWrapper.Base() {
                    override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor =
                        object : JsonObjectFormatVisitor.Base(context) {
                            override fun property(prop: BeanProperty) {
                                names += prop.name
                            }

                            override fun optionalProperty(prop: BeanProperty) {
                                names += prop.name
                            }
                        }
                },
            )
            return names
        }

        /**
         * The property Jackson takes [field] as, by its name, in the class being described, not the one that declares
         * the field: its creator is the one Jackson uses.
         */
        private fun propertyOf(field: FieldScope): BeanPropertyDefinition? =
            getBeanDescriptionForClass(field.declarationDetails.schemaTargetType).findProperties()
                .firstOrNull { it.internalName == field.declaredName }

        /**
         * Whether [member]'s value takes `null` as Wow's JSON reads and writes it (#7706): a Kotlin property's by its
         * type, a platform type (one inferred from Java's, `String!`) taking it; a Java property's unless it is a
         * primitive. A Java reference takes `null` whatever marks it (Jakarta's `@NotNull`, JSpecify's `@NonNull` or
         * `@NullMarked`, JetBrains'): Wow's JSON reads one a body leaves out, or gives `null`, as `null` and writes it
         * back so, and nothing refuses it for an event or a state. A value never `null` is a primitive, or a Kotlin
         * class's non-null property.
         */
        fun takesNull(member: MemberScope<*, *>): Boolean {
            KotlinMembers.typeOf(member)?.let { type -> return type.isMarkedNullable || KotlinMembers.isPlatform(type) }
            return !member.type.erasedType.isPrimitive
        }

        /**
         * Whether a body may not leave [field] out, as the class being described reads it, wherever the field is
         * declared: a Kotlin class's property as [isKotlinRequired] says; a Java class's primitive its creator takes (a
         * record's component, a `@JsonCreator`'s parameter), which Wow's JSON refuses a body without.
         */
        fun required(field: FieldScope): Boolean {
            val described = field.declarationDetails.schemaTargetType.erasedType
            return if (described.isAnnotationPresent(Metadata::class.java)) {
                isKotlinRequired(field)
            } else {
                field.type.erasedType.isPrimitive && propertyOf(field)?.constructorParameter != null
            }
        }

        /** Whether Jackson takes [field]'s property as write-only, by a mark on any of its members. */
        private fun writeOnly(field: FieldScope): Boolean {
            val property = getBeanDescriptionForClass(field.declaringType).findProperties()
                .firstOrNull { it.internalName == field.declaredName }
            return (property as? POJOPropertyBuilder)?.findAccess() == JsonProperty.Access.WRITE_ONLY
        }

        override fun getPropertyNameOverrideBasedOnJsonPropertyAnnotation(member: MemberScope<*, *>): String? {
            super.getPropertyNameOverrideBasedOnJsonPropertyAnnotation(member)?.let { return it }
            // A computed property is named as Jackson writes it: `total` of `getTotal()`.
            if (member is MethodScope) {
                return computed(member)?.name
            }
            if (member !is FieldScope) {
                return null
            }
            // A Kotlin constructor parameter's @JsonProperty is seen by Jackson, not on the field victools reads.
            val property = getBeanDescriptionForClass(member.declaringType).findProperties()
                .firstOrNull { it.internalName == member.declaredName }
            return property?.name?.takeIf { it != member.declaredName }
        }
    }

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

    /**
     * A polymorphic type (`@JsonTypeInfo`) as the generator writes it, the alternatives of the classes Wow's JSON writes
     * its values as ([PolymorphicTypes]: those `@JsonSubTypes` lists, or a sealed type's subclasses), each with its
     * discriminator (`anyOf`, `allOf` of one), and the `x-wow-class` of the base class, which the generator leaves out
     * of a polymorphic node: a reader of the schema names the type that holds them all, a state view the base class on
     * the api's class path.
     */
    private class Polymorphic(private val declared: Set<String>) : CustomDefinitionProviderV2 {
        /**
         * Whether Jackson writes [type] as one of its subtypes, it lists them or it is a sealed type of a type id, and
         * the module declares no schema of it ([declared], the keys of `wow { schemaOverrides }`).
         */
        fun isPolymorphic(type: Class<*>): Boolean = type.name !in declared &&
            (PolymorphicTypes.listsSubtypes(type) || PolymorphicTypes.sealedAlternatives(type) != null)

        /** The type of [member] as its own target when it is polymorphic, so its definition is [Polymorphic]'s. */
        fun declared(member: MemberScope<*, *>): List<ResolvedType>? =
            listOf(member.type).takeIf { isPolymorphic(member.type.erasedType) }

        override fun provideCustomSchemaDefinition(type: ResolvedType, context: SchemaGenerationContext): CustomDefinition? {
            if (!isPolymorphic(type.erasedType)) {
                return null
            }
            // A sealed type's subclasses are no subtypes the generator finds: its alternatives are written here, as it
            // writes those of `@JsonSubTypes`, each subclass then given its discriminator by the Jackson module.
            val alternatives = PolymorphicTypes.sealedAlternatives(type.erasedType)
            val definition = if (alternatives == null) {
                context.createStandardDefinition(type, this)
            } else {
                context.generatorConfig.createObjectNode().apply {
                    putArray(if (alternatives.size == 1) "allOf" else "anyOf").apply {
                        alternatives.forEach { add(context.createDefinitionReference(subtypeOf(type, it, context))) }
                    }
                }
            }
            definition.put(WireTypes.CLASS_KEYWORD, WireFormats.classOf(type))
            return CustomDefinition(
                definition,
                CustomDefinition.DefinitionType.STANDARD,
                CustomDefinition.AttributeInclusion.NO
            )
        }

        /**
         * The [subclass] of [type] with [type]'s arguments bound, as the Jackson module resolves a listed subtype: a
         * `Result<Money>` is an `Ok<Money>`, not an `Ok<T>` erased; a subclass whose declaration fixes them, a
         * `Failed : Result<Nothing>`, as it is declared.
         */
        private fun subtypeOf(type: ResolvedType, subclass: Class<*>, context: SchemaGenerationContext): ResolvedType =
            try {
                context.typeContext.resolveSubtype(type, subclass)
            } catch (_: IllegalArgumentException) {
                context.typeContext.resolve(subclass)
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

    private companion object {
        const val DEFS = "\$defs"

        /** The body classes of the system commands a fragment may list, by their full names. */
        val SYSTEM_BODIES: Map<String, Class<*>> = SystemCommandGroups.LISTED_BY_A_CONTRACT.commands

        private fun kotlinProperty(field: FieldScope) =
            if (field.declaringType.erasedType.isAnnotationPresent(Metadata::class.java)) {
                runCatching { field.rawMember.kotlinProperty }.getOrNull()
            } else {
                null
            }

        /**
         * A Kotlin property is required when it is non-null and no reader leaves it out: its constructor parameter has
         * no default, or it is not a constructor parameter (a property of the class body, which Jackson always writes).
         * The constructor is the described class's where it takes the property, else the declaring class's: a subclass
         * that does not take an inherited property leaves it as its declaring class reads it. The cases of a class
         * over one of the other language and of a secondary constructor are #7728's.
         */
        fun isKotlinRequired(field: FieldScope): Boolean {
            val property = kotlinProperty(field) ?: return false
            // The described class's constructor where it takes the property, else the declaring class's, as before.
            val parameter = parameterOf(field.declarationDetails.schemaTargetType.erasedType, field.declaredName)
                ?: parameterOf(field.declaringType.erasedType, field.declaredName)
                ?: return !property.returnType.isMarkedNullable
            return !parameter.isOptional && !parameter.type.isMarkedNullable
        }

        /** The parameter [name] of [type]'s primary constructor, or null when it has none of that name. */
        private fun parameterOf(type: Class<*>, name: String): KParameter? =
            runCatching { type.kotlin.primaryConstructor }.getOrNull()?.parameters?.firstOrNull { it.name == name }
    }
}
