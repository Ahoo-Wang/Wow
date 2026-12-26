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
import me.ahoo.wow.manifest.tools.codegen.StateViewDefaults
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.WrittenSchemaParity
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Type

/**
 * Writes the JSON Schemas of a Manifest's `$defs` with victools' generator and its Jackson and Jakarta modules, as
 * [SchemaIntrospector] says, over [mapper] and the walked [models]: the `x-wow-*` keywords by [queryKeywords], the
 * schemas the module declares by [overrides], those under [declaredOverrides], and the unwrapped properties a reader
 * may find [leftOut]. It tells [anyGetters] of each any-getter's values and [marks] of each access mark it meets,
 * which the introspection checks once every class is described.
 */
internal class VictoolsGenerator(
    private val mapper: JsonMapper,
    private val models: WrittenModels,
    private val queryKeywords: QueryFieldKeywords,
    private val overrides: SchemaOverrides,
    private val declaredOverrides: Set<String>,
    private val anyGetters: AnyGetterValues,
    private val marks: WriteOnlyMarks,
    private val leftOut: Set<String>,
    /** The class of a binary name; null for one the module does not have. */
    private val load: (String) -> Class<*>?,
) {
    private val generator: SchemaGenerator = generator()

    /**
     * The schemas of [types], of any `#/$defs/<class>` the schemas the module declared and that are used refer to,
     * and of the types they refer to: each of [types] under its key, or under its definition's where the generator
     * defines it, the others under their definitions' keys. What refers to an [existing] definition writes none.
     */
    fun generate(types: Map<String, Type>, existing: Set<String>): Map<String, Map<String, Any?>> {
        overrides.clearReferencedDefinitions()
        val builder = generator.buildMultipleSchemaDefinitions()
        val references = LinkedHashMap<String, ObjectNode>(types.size)
        types.forEach { (key, type) -> references[key] = builder.createSchemaReference(type) }
        // Keep #/$defs/<class> targets referenced by applied schemaOverrides in $defs so single-use targets are not
        // inlined away and override $refs do not dangle.
        val seen = HashSet<String>(references.keys).apply { addAll(existing) }
        while (true) {
            val pending = overrides.drainReferencedDefinitions().filter { it !in seen }
            if (pending.isEmpty()) break
            for (key in pending) {
                seen += key
                load(key)?.let { type -> references[key] = builder.createSchemaReference(type) }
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

    private fun generator(): SchemaGenerator {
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
            models,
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

    private companion object {
        const val DEFS = "\$defs"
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
