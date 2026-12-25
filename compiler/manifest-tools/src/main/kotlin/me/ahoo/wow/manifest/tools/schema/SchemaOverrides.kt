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
import com.fasterxml.classmate.TypeResolver
import com.fasterxml.jackson.annotation.JsonRawValue
import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2
import com.github.victools.jsonschema.generator.CustomPropertyDefinition
import com.github.victools.jsonschema.generator.CustomPropertyDefinitionProvider
import com.github.victools.jsonschema.generator.FieldScope
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.manifest.SchemaWalk
import me.ahoo.wow.manifest.tools.probe.JacksonReads
import me.ahoo.wow.manifest.tools.probe.WrittenShapes
import me.ahoo.wow.spi.json.WowEnums
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.introspect.ObjectIdInfo
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.databind.util.Converter
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.full.primaryConstructor

/**
 * The schemas a module declares in `wow { schemaOverrides }`, and the generation's stops that ask for one: a schema is
 * declared, not guessed, wherever Jackson writes a value with a serializer of its own (#6372, #6377).
 *
 * - A key names a class by its binary name (`a.b.Money`), or a property: the class that declares the accessor Jackson
 *   writes it by, `#`, and the property's name as that class declares it, whatever its JSON name (`a.b.Order#id`). An
 *   inherited property is so named by the class that declares it, once for every subclass, and one a class overrides
 *   by that class, an interface's annotated getter by each class that implements it.
 * - A declared schema stands for the whole class, or the whole property as written on the wire, whenever its key is
 *   present: a property's list items and map values included. The generator adds to a declared property only what it
 *   adds to any property: `null` to the types of one that can be null, and the keywords of its query annotations
 *   ([QueryKeywords]). A property's key wins over its type's.
 * - A key that names nothing here is ignored: a convention plugin's shared block may name classes a module does not
 *   hold.
 * - Without a declaration, the generation stops for a class of the application that Jackson does not write as an
 *   object (a custom serializer, a `@JsonValue`), for any class, an interface, an abstract class and an enum among
 *   them, that Jackson writes with a serializer or a converter of its own (`@JsonSerialize`, its own or a
 *   supertype's), and for a property written by a serializer of its own (`@JsonSerialize` with `using`,
 *   `converter`, `contentUsing` or `contentConverter`, or `@JsonRawValue`). Each stop prints the line that declares
 *   it. A property's key serializer (`keyUsing`) is no stop: a JSON object's keys are strings, which the schema
 *   does not constrain. A key Jackson writes by its `toString` is one, wherever a schema is declared ([MapKeys]).
 * - A held type, an interface, an abstract class or a sealed type of the application with no type id
 *   ([heldKindOf]), is declared wherever the generator meets it (#7833): Wow's JSON writes the class of the value
 *   held, by that class's own properties, which the type's do not say. One place decides for every position, as for
 *   a value type below, so the stop names the type, its kind and the three ways out: declare its schema, give it a
 *   type id, which [PolymorphicTypes] describes, or hold a concrete class. An open class held as itself is described
 *   by its own properties: what a subclass adds is written at names its schema does not declare, which a read leaves
 *   out.
 * - A value type, a class Jackson writes as the value of one member ([ValueMember]: a `@JsonValue` member, its own, a
 *   superclass's or an interface's getter, a Kotlin value class's `@JsonValue` function, else a value class's
 *   property; a `@JsonValue(false)` makes none), is declared wherever the generator meets it as a type of its own,
 *   whatever that member's value is: no object (a string, a list), as before, or an object of another class or a map,
 *   which the generator would describe by the class's own properties, where nothing is written (#7819). So is an
 *   enumeration whose `@JsonValue` member writes no scalar, asked ahead of the Jackson module ([enums]), which would
 *   describe its constants as strings. The stop names the class, its member and the member's type, and says that a
 *   declared schema describes what the member writes, its sensitive values marked. The generator meets a class with a
 *   `@JsonValue` member, an interface or an abstract class among them, wherever it is held, and a value class wherever
 *   the JVM holds it as itself: an element, a map's value, a type argument, a reference's referent, an any-getter's
 *   value. One place decides for every position, since what it sees is the class, never the use. A value class held as
 *   a property, nullable or computed, is its member's type on the JVM, which the generator describes, as written, but
 *   in the two shapes [ValueClassProperties] finds, on which the generation stops, the property's or the class's
 *   declared schema standing: a generic value class held as `Object` whose type argument can hold an object of the
 *   application's, which no read masks below any value, and a value class Jackson writes by a `@JsonValue` function of
 *   another type than the one the JVM holds. A value type unwrapped stops the generation too ([UnwrappedMembers]):
 *   Jackson writes it under the property's name.
 * - A declared schema says what is written, and changes nothing of what is read. So a value class that Wow's JSON does
 *   not read back as the same value, or writes without the type id of what it holds ([UnreadValueClasses]), or writes
 *   as a signed carrier ([UnsignedValueClasses]), is refused before any key here is asked.
 * - A Jackson tree (`tools.jackson.databind`'s, which Wow's JSON writes as the JSON it holds) is described as Jackson
 *   writes it, with no declaration: an `ObjectNode` is an object, an `ArrayNode` an array, any other `JsonNode` any
 *   value ([treeSchemaOf]). A declared schema of one wins, as of any class. A Jackson 2 tree
 *   (`com.fasterxml.jackson.databind.JsonNode`) stops the generation, declared or not: Wow's JSON is Jackson 3's,
 *   which writes it as a bean of its getters, not as the JSON it holds.
 * - It also stops for a property holding a platform class, itself or as its container's element, that Wow's JSON
 *   writes as no object and that is no scalar Wow describes ([WireTypes.SCALARS]): a `Charset`, an `AtomicLong`, a
 *   `kotlin.time.Duration` in a list. The generator would describe it by its fields, which are not what is written.
 */
internal class SchemaOverrides(declared: Map<String, ObjectNode>, private val mapper: JsonMapper) {
    private val classes: Map<String, ObjectNode> = declared.filterKeys { PROPERTY !in it }
    private val properties: Map<String, ObjectNode> = declared.filterKeys { PROPERTY in it }
    private val descriptions = ConcurrentHashMap<Class<*>, BeanDescription>()
    private val readDescriptions = ConcurrentHashMap<Class<*>, BeanDescription>()
    private val referencedKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Clears `$defs` keys recorded from applied schema overrides before a generation pass. */
    fun clearReferencedDefinitions() {
        referencedKeys.clear()
    }

    /** Drains the `$defs` keys referenced via `#/$defs/<key>` inside schema overrides applied so far. */
    fun drainReferencedDefinitions(): Set<String> {
        if (referencedKeys.isEmpty()) return emptySet()
        val drained = referencedKeys.toSet()
        referencedKeys.removeAll(drained)
        return drained
    }

    private fun declaredCopy(schema: ObjectNode): ObjectNode {
        referencedKeys += SchemaWalk.refKeys(mapper.convertValue(schema, Map::class.java))
        return schema.deepCopy()
    }

    /** Resolves a reference's referent where no argument is it, its cache going with this generation. */
    private val resolver = TypeResolver()

    /** The definition of a declared class, a Wow mix-in polymorph, a Wow enumeration, or none: the generator's own. */
    val types: CustomDefinitionProviderV2 = CustomDefinitionProviderV2 { type, context -> definitionOf(type, context) }

    /**
     * The definition of an enumeration whose `@JsonValue` member writes a non-string scalar (numeric or boolean) or no
     * scalar ([writtenByMember]): explicit `schemaOverrides` win first, non-scalar values stop, and numeric/boolean
     * `@JsonValue` enums derive their JSON Schema `type`, `format`, and `enum` values from the serialized constants.
     * Asked ahead of the Jackson module, which always types flattened `@JsonValue` enums as `string`.
     */
    val enums: CustomDefinitionProviderV2 = CustomDefinitionProviderV2 { type, _ ->
        val rawClass = type.erasedType
        if (!rawClass.isEnum || !isOwnClass(rawClass) || rawClass in WowEnums.TYPES) {
            null
        } else {
            classes[rawClass.name]?.let { return@CustomDefinitionProviderV2 CustomDefinition(declaredCopy(it)) }
            val member = ValueMember.of(rawClass) ?: return@CustomDefinitionProviderV2 null
            check(!hasOwnSerializer(rawClass)) {
                "Jackson writes ${rawClass.name} with a serializer of its own (@JsonSerialize using or converter), " +
                    "so its schema cannot be introspected: ${declaration(rawClass.name)}."
            }
            check(!hasObjectIdentity(rawClass)) {
                "Jackson writes ${rawClass.name} with object identity (@JsonIdentityInfo), so a reference can be " +
                    "written as an id alone and cannot be read back from a standalone document: " +
                    "${declaration(rawClass.name)}."
            }
            if (!isScalar(member.rawType)) {
                error(valueTypeStop(rawClass, member))
            }
            JsonValueSchemas.nonStringScalarEnumOf(
                rawClass = rawClass,
                member = member,
                mapper = mapper,
                hasCustomEncoding = { hasOwnSerializer(it) || hasObjectIdentity(it) },
            ) {
                error(valueTypeStop(rawClass, member))
            }?.let { CustomDefinition(it) }
        }
    }

    /** The definition of a declared property, or none: its type's. */
    fun <M : MemberScope<*, *>> members(): CustomPropertyDefinitionProvider<M> =
        CustomPropertyDefinitionProvider { member, _: SchemaGenerationContext -> definitionOf(member) }

    private fun definitionOf(type: ResolvedType, context: SchemaGenerationContext): CustomDefinition? {
        val rawClass = type.erasedType
        check(!isJackson2Tree(rawClass)) {
            "Wow's JSON is Jackson 3's, which writes ${rawClass.name}, a Jackson 2 tree, as a bean of its getters " +
                "(\"nodeType\", \"object\", ...), not as the JSON it holds: hold a tools.jackson.databind.JsonNode, " +
                "ObjectNode or ArrayNode instead."
        }
        classes[rawClass.name]?.let { return CustomDefinition(declaredCopy(it)) }
        // A framework polymorphic type whose @JsonTypeInfo/@JsonSubTypes live on a WowJson mix-in (#8065).
        WowMixInSchemas.WOW_JSON.definitionOf(type, context, types)?.let { return it }
        // Written as the JSON it holds: inline, and named by no class, as a free shape is.
        treeSchemaOf(rawClass)?.let {
            return CustomDefinition(it, CustomDefinition.DefinitionType.INLINE, CustomDefinition.AttributeInclusion.NO)
        }
        // A Wow enumeration is written by its wire names; a domain's, by its constants' names.
        if (rawClass in WowEnums.TYPES) {
            val values = rawClass.enumConstants.map { it as Enum<*> }.filter { it.name != UNKNOWN }
            return CustomDefinition(
                mapper.createObjectNode().put("type", "string").apply {
                    putArray("enum").apply { values.forEach { add(WireNames.of(it)) } }
                },
            )
        }
        // A concrete class written by an enabled @JsonValue member returning a platform scalar (#9052).
        jsonValueScalarSchemaOf(rawClass)?.let { return CustomDefinition(it) }
        check(!isApplicationClass(rawClass) || isWrittenAsObject(rawClass, mapper)) {
            "Jackson does not write ${rawClass.name} as an object (a custom serializer or @JsonValue), so its " +
                "schema cannot be introspected: ${declaration(rawClass.name)}."
        }
        // Else written as its member's value, another class's object or a map, an interface's or an abstract class's
        // whatever it is: not as an object of its own properties (#7819).
        writtenByMember(rawClass)?.let { member -> error(valueTypeStop(rawClass, member)) }
        check(!isOwnClass(rawClass) || !hasOwnSerializer(rawClass)) {
            "Jackson writes ${rawClass.name} with a serializer of its own (@JsonSerialize using or converter), " +
                "so its schema cannot be introspected: ${declaration(rawClass.name)}."
        }
        check(!isOwnClass(rawClass) || !hasObjectIdentity(rawClass)) {
            "Jackson writes ${rawClass.name} with object identity (@JsonIdentityInfo), so a reference can be written " +
                "as an id alone and cannot be read back from a standalone document: ${declaration(rawClass.name)}."
        }
        // Else written as the class of the value held, by that class's properties, under no type id (#7833).
        heldKindOf(rawClass)?.let { kind -> error(heldTypeStop(rawClass, kind)) }
        return null
    }

    /**
     * What kind of type [rawClass] is when Wow's JSON writes a value held as it as the class of that value, with no type
     * id that names the class ([PolymorphicTypes.hasTypeId]): an interface, an abstract class or a sealed type of the
     * application ([isOwnClass]), and no enumeration; null for any other class. What is written
     * is whatever class is held, by its own properties, which the declared type's do not say: a class of more
     * properties, at names the schema does not declare, or a value type, as its member's value, where an object is
     * declared. A type Jackson is told the class of (`@JsonSerialize(as = …)`, `@JsonDeserialize(as = …)`) is one too:
     * the generator describes a type by its own declaration, as it does at every position.
     */
    private fun heldKindOf(rawClass: Class<*>): String? = when {
        !isOwnClass(rawClass) || rawClass.isEnum -> null
        PolymorphicTypes.hasTypeId(rawClass) -> null
        rawClass.isSealed || rawClass.isAnnotationPresent(Metadata::class.java) && rawClass.kotlin.isSealed ->
            "a sealed type"
        rawClass.isInterface -> "an interface"
        Modifier.isAbstract(rawClass.modifiers) -> "an abstract class"
        else -> null
    }

    /** The stop on [rawClass], a type of the [kind] [heldKindOf] finds, met as the type of a value. */
    private fun heldTypeStop(rawClass: Class<*>, kind: String): String =
        "Wow's JSON writes a value held as ${rawClass.name}, $kind with no type id, as the class of the value, by " +
            "that class's own properties, which ${rawClass.simpleName}'s do not say, so its schema would not be what " +
            "is written: ${declaration(rawClass.name)}, the schema of every class it holds, each @Sensitive value " +
            "marked (x-wow-sensitive), give it a type id (@JsonTypeInfo) and the classes it holds (@JsonSubTypes, or " +
            "a sealed type's subclasses), or hold a concrete class."

    /** Whether the module declares the schema of [type], a class. */
    fun declares(type: Class<*>): Boolean = type.name in classes

    /** Whether the module declares the schema of the property [member] is (`<class>#<property>`). */
    fun declares(member: MemberScope<*, *>): Boolean = bindingOf(member)?.let { it.key in properties } == true

    /** Resolved property key and Jackson member for [member], falling back to deserialization for `WRITE_ONLY`. */
    private data class MemberBinding(val key: String, val member: AnnotatedMember, val serialized: Boolean)

    /**
     * The key a declaration of [member]'s property takes, and the Jackson member behind it; falls back to
     * deserialization metadata for `WRITE_ONLY` properties that have no serialization accessor (#11272).
     */
    private fun bindingOf(member: MemberScope<*, *>): MemberBinding? {
        val declaring = member.declaringType.erasedType
        if (!isOwnClass(declaring)) return null
        propertyOf(declaring, member)?.let { property ->
            property.accessor?.let { accessor ->
                return MemberBinding(
                    "${accessor.declaringClass.name}$PROPERTY${property.internalName}",
                    accessor,
                    serialized = true,
                )
            }
        }
        val readDescription = readDescriptionOf(declaring)
        val readProperty = readPropertyOf(readDescription, member) ?: return null
        if (!JacksonReads.reads(readDescription, readProperty.internalName, mapper)) return null
        val readMember = readProperty.field ?: readProperty.setter ?: readProperty.mutator ?: return null
        return MemberBinding(
            "${readMember.declaringClass.name}$PROPERTY${readProperty.internalName}",
            readMember,
            serialized = false,
        )
    }

    private fun definitionOf(member: MemberScope<*, *>): CustomPropertyDefinition? {
        val binding = bindingOf(member) ?: return null
        val key = binding.key
        properties[key]?.let { return CustomPropertyDefinition(declaredCopy(it)) }
        if (binding.serialized) {
            check(!hasOwnSerializer(binding.member)) {
                "Jackson writes $key with a serializer of its own (@JsonSerialize using, converter, contentUsing or " +
                    "contentConverter, or @JsonRawValue), so its schema cannot be introspected: ${declaration(key)}."
            }
            check(!hasObjectIdentity(binding.member)) {
                "Jackson writes $key with object identity (@JsonIdentityInfo or @JsonIdentityReference), writing an id " +
                    "instead of the object, which cannot be read back from a standalone document: ${declaration(key)}."
            }
        }
        wrappedDuration(KotlinMembers.typeOf(member))?.let { wrapper ->
            error(
                "Wow's JSON writes $key, a ${wrapper.name} over a kotlin.time.Duration, as Kotlin's internal " +
                    "encoding of the duration, which no unit reads: ${declaration(key)}, or hold a " +
                    "kotlin.time.Duration.",
            )
        }
        val kotlinType = KotlinMembers.typeOf(member)
        val held = member.type.erasedType
        ValueClassProperties.erasedOf(kotlinType, held)?.let { erased ->
            // The class's declared schema stands for it held as a property too, as it does met as a type.
            classes[erased.wrapper.java.name]?.let { return CustomPropertyDefinition(declaredCopy(it)) }
            val written = ValueMember.of(erased.wrapper.java)
            error(
                "Wow's JSON writes $key, a $kotlinType, as the value of $written, of its type argument " +
                    "${erased.argument}, which the JVM holds as ${held.name} here, so its schema would be any value, " +
                    "below which no read masks a sensitive value the argument holds: ${declaration(key)} or " +
                    "${declaration(erased.wrapper.java.name)}, ${marked("$written")}, or hold ${erased.argument} itself.",
            )
        }
        ValueClassProperties.jsonValueOf(kotlinType, held)?.let { valued ->
            classes[valued.wrapper.java.name]?.let { return CustomPropertyDefinition(declaredCopy(it)) }
            jsonValueScalarSchemaOf(valued.wrapper.java)?.let { return CustomPropertyDefinition(it) }
            error(
                "Wow's JSON writes $key, a $kotlinType, as the value of its @JsonValue member ${valued.member}, a " +
                    "${valued.member.typeName}, where the JVM holds the value class's property, a ${held.name}, so " +
                    "its schema would not be what is written: ${declaration(key)} or " +
                    "${declaration(valued.wrapper.java.name)}, ${marked("${valued.member}")}, or hold " +
                    "${valued.member.typeName} itself.",
            )
        }
        unwritten(member.type)?.let { type ->
            error(
                if (type == Void::class.java) {
                    "$key holds java.lang.Void (Kotlin Nothing?), which can only ever hold null and is not a " +
                        "supported contract type: declare the nullable supertype (for example Long? or String?) " +
                        "instead, or ${declaration(key)}."
                } else {
                    "Wow's JSON does not write ${type.name}, which $key holds, as an object, and it is no scalar Wow " +
                        "describes, so its schema would not be what is written: ${declaration(key)}, or hold it as a " +
                        "String."
                },
            )
        }
        return null
    }

    /**
     * The value class [type] is, when it holds a `kotlin.time.Duration`, itself or through value classes: the Kotlin
     * module writes it unboxed, the duration's internal `long`, which the conversion of a `Duration` does not reach.
     */
    private fun wrappedDuration(type: KType?): Class<*>? {
        val wrapper = type?.classifier as? KClass<*> ?: return null
        var current: KClass<*> = wrapper
        while (current.isValue) {
            current = current.primaryConstructor?.parameters?.singleOrNull()?.type?.classifier as? KClass<*>
                ?: return null
            if (current == kotlin.time.Duration::class) return wrapper.java
        }
        return null
    }

    /**
     * The member Jackson writes [rawClass] by, its value in place of an object of its own properties ([ValueMember]: a
     * `@JsonValue` member, a Kotlin value class's property), for a class of the application of any kind. Null for any
     * other, and for an enumeration whose `@JsonValue` member writes a scalar: the generator describes its constants by
     * their values, as written.
     */
    private fun writtenByMember(rawClass: Class<*>): ValueMember? {
        if (!isOwnClass(rawClass)) return null
        val member = ValueMember.of(rawClass) ?: return null
        return member.takeUnless { rawClass.isEnum && isScalar(member.rawType) }
    }

    /**
     * The scalar JSON Schema auto-derived for a concrete class written by an enabled `@JsonValue` member whose return
     * type is a known platform scalar ([WireTypes.SCALARS]), unless the class declares a custom serializer or object
     * identity of its own (#9052). Sensitive value types also carry their `x-wow-sensitive` and `x-wow-mask` keywords
     * (#9389). Null for enumerations, interfaces, abstract classes, value classes without `@JsonValue`, or `@JsonValue`
     * members returning non-scalar types.
     */
    private fun jsonValueScalarSchemaOf(rawClass: Class<*>): ObjectNode? {
        if (!isApplicationClass(rawClass) || hasOwnSerializer(rawClass) || hasObjectIdentity(rawClass)) return null
        return JsonValueSchemas.scalarClassSchemaOf(rawClass, mapper)
    }

    /** The stop on [rawClass], a value type Jackson writes as the value of its [member], met as a type of its own. */
    private fun valueTypeStop(rawClass: Class<*>, member: ValueMember): String =
        "Jackson writes ${rawClass.name} as the value of its member $member, a ${member.typeName}, not as its own " +
            "properties or constants, so its schema would not be what is written: ${declaration(rawClass.name)}, " +
            "${marked("$member")}, or hold ${member.typeName} itself."

    /** A class Wow's JSON writes as a scalar: a primitive, a platform scalar ([WireTypes.SCALARS]), an enumeration. */
    private fun isScalar(type: Class<*>): Boolean = type.isPrimitive || type in WireTypes.SCALARS || type.isEnum

    /**
     * Why a value declared as [type] that is no property of a class, an any-getter's map ([AnyGetterValues]), stops the
     * generation as a property of [type] does: a platform class among its values that Wow's JSON writes as no object
     * and that is no scalar Wow describes ([unwritten]); null when none is.
     */
    fun unwrittenIn(type: ResolvedType): String? = unwritten(type)?.let {
        if (it == Void::class.java) {
            "They hold java.lang.Void (Kotlin Nothing?), which can only ever hold null and is not a supported " +
                "contract type: declare the nullable supertype (for example Long? or String?) instead, or " +
                "${declaration(it.name)}."
        } else {
            "Wow's JSON does not write ${it.name}, which they hold, as an object, and it is no scalar Wow describes, " +
                "so its schema would not be what is written: ${declaration(it.name)}, or hold it as a String."
        }
    }

    /**
     * The platform class in [type], itself or an element of its container (a collection's, a reference's
     * ([ReferenceTypes]), a map's value, an array's), that Wow's JSON does not write as an object while the generator
     * describes it as one: no scalar of [WireTypes.SCALARS], no enumeration, no class of a declared schema. A `char[]`
     * is one: Jackson writes it as a string, though its format visitor calls it an array.
     */
    private fun unwritten(type: ResolvedType): Class<*>? {
        ReferenceTypes.describedReferentOf(type, resolver::resolve)?.let { return unwritten(it) }
        val rawClass = type.erasedType
        return when {
            rawClass == CharArray::class.java -> rawClass
            rawClass.isArray -> type.arrayElementType?.let(::unwritten)
            Map::class.java.isAssignableFrom(rawClass) -> type.typeParameters.getOrNull(1)?.let(::unwritten)
            rawClass in CONTAINERS || Collection::class.java.isAssignableFrom(rawClass) ->
                type.typeParameters.firstOrNull()?.let(::unwritten)
            else -> rawClass.takeUnless(::isDescribed)
        }
    }

    /**
     * Whether the generator describes [rawClass], no container, as Wow's JSON writes it: a primitive, an enumeration,
     * an application's class, a scalar, one it describes as any value, a declared one, or one written as an object.
     */
    private fun isDescribed(rawClass: Class<*>): Boolean =
        rawClass.isPrimitive || rawClass.isEnum || isOwnClass(rawClass) || rawClass in WireTypes.SCALARS ||
            rawClass in GENERATOR_TYPES || rawClass.name in classes || isWrittenAsObject(rawClass, WowJson.mapper)

    /** The property Jackson writes by [member]: a field of [declaring], or the getter of a computed property. */
    private fun propertyOf(declaring: Class<*>, member: MemberScope<*, *>): BeanPropertyDefinition? {
        val properties = descriptions.computeIfAbsent(declaring) {
            val config = mapper.serializationConfig()
            val introspector = config.classIntrospectorInstance()
            val type = mapper.typeFactory.constructType(it)
            introspector.introspectForSerialization(type, introspector.introspectClassAnnotations(type))
        }.findProperties()
        return if (member is FieldScope) {
            properties.firstOrNull { it.internalName == member.declaredName }
        } else {
            properties.firstOrNull { it.getter?.name == member.rawMember.name }
        }
    }

    private fun readDescriptionOf(declaring: Class<*>): BeanDescription =
        readDescriptions.computeIfAbsent(declaring) { JacksonReads.reading(it, mapper) }

    /** The property Jackson reads for [member], used for `WRITE_ONLY` properties that have no writing accessor. */
    private fun readPropertyOf(description: BeanDescription, member: MemberScope<*, *>): BeanPropertyDefinition? {
        val properties = description.findProperties()
        return if (member is FieldScope) {
            properties.firstOrNull { it.internalName == member.declaredName || it.field?.name == member.declaredName }
        } else {
            properties.firstOrNull {
                it.getter?.name == member.rawMember.name || it.setter?.name == member.rawMember.name
            }
        }
    }

    private fun isApplicationClass(rawClass: Class<*>): Boolean =
        isOwnClass(rawClass) && !rawClass.isEnum && !rawClass.isInterface && !Modifier.isAbstract(rawClass.modifiers)

    /** A class of the application, of any kind: no primitive, array or platform class. */
    private fun isOwnClass(rawClass: Class<*>): Boolean =
        !rawClass.isPrimitive && !rawClass.isArray && PLATFORM_PACKAGES.none { rawClass.name.startsWith(it) }

    /**
     * The schema of a Jackson tree of [rawClass], as Wow's JSON writes it, the JSON it holds: an `ObjectNode` an
     * object, an `ArrayNode` an array, any other `JsonNode` (one of either, or a value node) any value, `{}`; null for
     * any other class.
     */
    private fun treeSchemaOf(rawClass: Class<*>): ObjectNode? = when {
        !JsonNode::class.java.isAssignableFrom(rawClass) -> null
        ObjectNode::class.java.isAssignableFrom(rawClass) -> mapper.createObjectNode().put(TYPE, "object")
        ArrayNode::class.java.isAssignableFrom(rawClass) -> mapper.createObjectNode().put(TYPE, "array")
        else -> mapper.createObjectNode()
    }

    /** Whether [rawClass] is a Jackson 2 tree, named so that this module needs no Jackson 2 on its class path. */
    private fun isJackson2Tree(rawClass: Class<*>): Boolean =
        generateSequence(rawClass) { it.superclass }.any { it.name == JACKSON_2_TREE }

    /** Whether Jackson's annotations give [rawClass] a serializer or a converter of its own. */
    private fun hasOwnSerializer(rawClass: Class<*>): Boolean {
        val config = mapper.serializationConfig()
        val annotations = config.classIntrospectorInstance()
            .introspectClassAnnotations(mapper.typeFactory.constructType(rawClass))
        val introspector = config.annotationIntrospector
        return introspector.findSerializer(config, annotations) != null ||
            introspector.findSerializationConverter(config, annotations) != null
    }

    /**
     * Whether a property's own annotations, which Jackson merges onto its [accessor] from its field, getter and
     * constructor parameter, give it a serializer of its own. Read from the annotations, not the introspector, which
     * also answers with the Kotlin module's own converters, such as a value class's, which the generator describes as
     * Jackson writes them.
     */
    private fun hasOwnSerializer(accessor: AnnotatedMember): Boolean {
        val serialize = accessor.getAnnotation(JsonSerialize::class.java)
        val serializes = serialize != null && (
            serialize.using.java != ValueSerializer.None::class.java ||
                serialize.contentUsing.java != ValueSerializer.None::class.java ||
                serialize.converter.java != Converter.None::class.java ||
                serialize.contentConverter.java != Converter.None::class.java
            )
        return serializes || accessor.getAnnotation(JsonRawValue::class.java)?.value == true
    }

    /** Whether Jackson's annotations give [rawClass] an object identity (`@JsonIdentityInfo`, #7937). */
    private fun hasObjectIdentity(rawClass: Class<*>): Boolean {
        val config = mapper.serializationConfig()
        val annotations = config.classIntrospectorInstance()
            .introspectClassAnnotations(mapper.typeFactory.constructType(rawClass))
        return config.annotationIntrospector.findObjectIdInfo(config, annotations) != null
    }

    /**
     * Whether a property's annotations give it an object identity (`@JsonIdentityInfo`) or force writing it as an
     * object id (`@JsonIdentityReference(alwaysAsId = true)`, #7937).
     */
    private fun hasObjectIdentity(accessor: AnnotatedMember): Boolean {
        val config = mapper.serializationConfig()
        val introspector = config.annotationIntrospector
        return introspector.findObjectIdInfo(config, accessor) != null ||
            introspector.findObjectReferenceInfo(config, accessor, ObjectIdInfo.empty())?.alwaysAsId == true
    }

    /**
     * Whether [writer] writes [rawClass] as an object, by its format visitor. A platform class is asked of Wow's JSON
     * (`WowJson.mapper`), which writes it. An application's class is asked of the generator's [mapper], which
     * describes it, the Kotlin module alone: Wow's JSON registers no module beyond its own and discovers none, so
     * the two differ only for the classes of Wow that it writes with serializers of its own (`AggregateRef`,
     * `Transport`, a published state). An `AggregateRef`'s writes the shape its class has, which the generator
     * describes; Wow's JSON, whose serializer has no format visitor, would call it no object and refuse every state
     * holding one (`WireScalarsTest`).
     */
    private fun isWrittenAsObject(rawClass: Class<*>, writer: JsonMapper): Boolean {
        var isObject = false
        writer.acceptJsonFormatVisitor(
            rawClass,
            object : JsonFormatVisitorWrapper.Base() {
                override fun expectObjectFormat(type: JavaType): JsonObjectFormatVisitor? {
                    isObject = true
                    return null
                }
            },
        )
        return isObject
    }

    private companion object {
        /** The separator of a property's key: the class's binary name, `#`, the property's declared name. */
        const val PROPERTY = "#"

        const val TYPE = "type"

        /** The base class of Jackson 2's trees, which Wow's JSON, Jackson 3's, does not write as JSON. */
        const val JACKSON_2_TREE = WrittenShapes.JACKSON_2_TREE

        /** The value a reader older than its writer reads an unknown value as, which no writer writes. */
        const val UNKNOWN = "UNKNOWN"
        val PLATFORM_PACKAGES = WrittenShapes.PLATFORM_PACKAGES

        /**
         * The containers, beside a collection and a reference ([ReferenceTypes]), whose elements the generator
         * describes: their first type argument. An `Iterable` only as declared: a `Path` is one, which Jackson writes
         * as a string.
         */
        val CONTAINERS = setOf(Iterable::class.java, Sequence::class.java)

        /** The platform classes the generator describes as Jackson writes them, though no scalar of Wow's: any value. */
        val GENERATOR_TYPES = setOf(Any::class.java, Number::class.java, CharSequence::class.java)

        fun declaration(key: String): String = "declare it in wow { schemaOverrides.put(\"$key\", \"<JSON Schema>\") }"

        /** What a declared schema of a value type describes: what its [member] writes, its sensitive values marked. */
        fun marked(member: String): String =
            "the schema of what $member writes, each @Sensitive value it holds marked (x-wow-sensitive)"
    }
}
