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

package me.ahoo.wow.manifest.tools.generate

import com.fasterxml.jackson.annotation.JsonRawValue
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.DescribedMember
import me.ahoo.wow.manifest.tools.model.ValueMember
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.manifest.tools.schema.PolymorphicTypes
import me.ahoo.wow.manifest.tools.schema.QueryFieldKeywords
import me.ahoo.wow.manifest.tools.schema.ValueClassProperties
import me.ahoo.wow.manifest.tools.schema.WireTypes
import me.ahoo.wow.manifest.tools.schema.WowMixInSchemas
import me.ahoo.wow.spi.json.WowEnums
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.ObjectIdInfo
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper
import tools.jackson.databind.jsonFormatVisitors.JsonObjectFormatVisitor
import tools.jackson.databind.util.Converter
import java.lang.reflect.Modifier
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.full.primaryConstructor

/**
 * Contract guards enforced during generation for every visited type and property, including `#/$defs/<class>` targets
 * referenced by `wow { schemaOverrides }` and the map values of an `@JsonAnyGetter`.
 */
internal object SchemaGuards {
    private val GENERATOR_TYPES = setOf(Any::class.java, Number::class.java, CharSequence::class.java)

    /** Refuses unsupported [rawClass] shapes when no schema override or [mixIns] declares them. */
    fun checkType(
        rawClass: Class<*>,
        declared: DeclaredSchemas,
        mixIns: WowMixInSchemas = WowMixInSchemas.WOW_JSON,
    ) {
        check(!isJackson2Tree(rawClass)) {
            "Wow's JSON is Jackson 3's, which writes ${rawClass.name}, a Jackson 2 tree, as a bean of its getters " +
                "(\"nodeType\", \"object\", ...), not as the JSON it holds: hold a tools.jackson.databind.JsonNode, " +
                "ObjectNode or ArrayNode instead."
        }
        if (declared.declares(rawClass) || rawClass in WowEnums.TYPES || JsonNode::class.java.isAssignableFrom(rawClass)) {
            return
        }
        if (mixIns.mixInSpecOf(rawClass) != null || mixIns.subtypeOf(rawClass) != null) {
            return
        }
        if (!DeclaredSchemas.isOwn(rawClass)) return
        if (rawClass.isEnum) {
            check(!hasOwnSerializer(rawClass)) {
                "Jackson writes ${rawClass.name} with a serializer of its own (@JsonSerialize using or converter), " +
                    "so its schema cannot be introspected: ${declaration(rawClass.name)} and give it a reader."
            }
            check(!hasObjectIdentity(rawClass)) {
                "Jackson writes ${rawClass.name} with object identity (@JsonIdentityInfo), so a reference can be " +
                    "written as an id alone and cannot be read back from a standalone document: " +
                    "${declaration(rawClass.name)} and give it a reader."
            }
            ValueMember.of(rawClass)?.takeUnless { isScalar(it.rawType) }?.let { error(valueTypeStop(rawClass, it)) }
            return
        }
        if (declared.scalarOf(rawClass) != null) return
        val concrete = !rawClass.isInterface && !Modifier.isAbstract(rawClass.modifiers)
        check(!concrete || isWrittenAsObject(rawClass, Json.mapper)) {
            "Jackson does not write ${rawClass.name} as an object (a custom serializer or @JsonValue), so its " +
                "schema cannot be introspected: ${declaration(rawClass.name)} and give it a reader."
        }
        ValueMember.of(rawClass)?.let { error(valueTypeStop(rawClass, it)) }
        check(!hasOwnSerializer(rawClass)) {
            "Jackson writes ${rawClass.name} with a serializer of its own (@JsonSerialize using or converter), " +
                "so its schema cannot be introspected: ${declaration(rawClass.name)} and give it a reader."
        }
        check(!hasObjectIdentity(rawClass)) {
            "Jackson writes ${rawClass.name} with object identity (@JsonIdentityInfo), so a reference can be written " +
                "as an id alone and cannot be read back from a standalone document: ${declaration(rawClass.name)} and " +
                "give it a reader."
        }
        heldKindOf(rawClass)?.let { error(heldTypeStop(rawClass, it)) }
    }

    /** Refuses unsupported property shapes on [member] (holding [type]) when no schema override declares them. */
    fun checkMember(member: DescribedMember, type: SchemaType, declared: DeclaredSchemas) {
        val key = declared.keyOf(member) ?: return
        if (declared.declares(member)) return
        checkAccessor(member, key)
        wrappedDuration(member.kotlinType)?.let { wrapper ->
            error(
                "Wow's JSON writes $key, a ${wrapper.name} over a kotlin.time.Duration, as Kotlin's internal " +
                    "encoding of the duration, which no unit reads: ${declaration(key)} and give it a reader, or " +
                    "hold a kotlin.time.Duration.",
            )
        }
        checkValueClassMember(key, member.kotlinType, type.raw, declared)
        unwritten(type, declared)?.let { bad ->
            error(
                if (bad == Void::class.java) {
                    "$key holds java.lang.Void (Kotlin Nothing?), which can only ever hold null and is not a " +
                        "supported contract type: declare the nullable supertype (for example Long? or String?) " +
                        "instead, or ${declaration(key)} and give it a reader."
                } else {
                    "Wow's JSON does not write ${bad.name}, which $key holds, as an object, and it is no scalar Wow " +
                        "describes, so its schema would not be what is written: ${declaration(key)} and give it a " +
                        "reader, or hold it as a String."
                },
            )
        }
    }

    private fun checkAccessor(member: DescribedMember, key: String) {
        val accessor = describedAccessor(member) ?: return
        check(!hasOwnSerializer(accessor)) {
            "Jackson writes $key with a serializer of its own (@JsonSerialize using, converter, contentUsing or " +
                "contentConverter, or @JsonRawValue), so its schema cannot be introspected: ${declaration(key)} " +
                "and give it a reader."
        }
        check(!hasObjectIdentity(accessor)) {
            "Jackson writes $key with object identity (@JsonIdentityInfo or @JsonIdentityReference), writing an id " +
                "instead of the object, which cannot be read back from a standalone document: ${declaration(key)} " +
                "and give it a reader."
        }
    }

    private fun checkValueClassMember(
        key: String,
        kotlinType: KType?,
        held: Class<*>,
        declared: DeclaredSchemas,
    ) {
        ValueClassProperties.erasedOf(kotlinType, held)?.let { erased ->
            if (!declared.declares(erased.wrapper.java)) {
                val written = ValueMember.of(erased.wrapper.java)
                error(
                    "Wow's JSON writes $key, a $kotlinType, as the value of $written, of its type argument " +
                        "${erased.argument}, which the JVM holds as ${held.name} here, so its schema would be any " +
                        "value, below which no read masks a sensitive value the argument holds: ${declaration(key)} " +
                        "or ${declaration(erased.wrapper.java.name)}, ${marked("$written")}, and give it a reader, " +
                        "or hold ${erased.argument} itself.",
                )
            }
        }
        ValueClassProperties.jsonValueOf(kotlinType, held)?.let { valued ->
            if (!declared.declares(valued.wrapper.java) && declared.scalarOf(valued.wrapper.java) == null) {
                error(
                    "Wow's JSON writes $key, a $kotlinType, as the value of its @JsonValue member ${valued.member}, " +
                        "a ${valued.member.typeName}, where the JVM holds the value class's property, a " +
                        "${held.name}, so its schema would not be what is written: ${declaration(key)} or " +
                        "${declaration(valued.wrapper.java.name)}, ${marked("${valued.member}")}, and give it a " +
                        "reader, or hold ${valued.member.typeName} itself.",
                )
            }
        }
    }

    /** Why [type], held by an any-getter, stops for an unwritten platform class; null when none is. */
    fun unwrittenIn(type: SchemaType, declared: DeclaredSchemas): String? = unwritten(type, declared)?.let {
        if (it == Void::class.java) {
            "They hold java.lang.Void (Kotlin Nothing?), which can only ever hold null and is not a supported " +
                "contract type: declare the nullable supertype (for example Long? or String?) instead, or " +
                "${declaration(it.name)} and give it a reader."
        } else {
            "Wow's JSON does not write ${it.name}, which they hold, as an object, and it is no scalar Wow describes, " +
                "so its schema would not be what is written: ${declaration(it.name)} and give it a reader, or hold " +
                "it as a String."
        }
    }

    private fun unwritten(type: SchemaType, declared: DeclaredSchemas): Class<*>? {
        val bare = type.value
        References.referentOf(bare)?.let { return unwritten(it, declared) }
        val raw = bare.raw
        return when {
            raw == CharArray::class.java -> raw
            bare.component != null -> unwritten(bare.component, declared)
            bare.isMap -> bare.arguments.getOrNull(1)?.let { unwritten(it, declared) }
            raw in QueryFieldKeywords.CONTAINERS || bare.isCollection ->
                bare.arguments.firstOrNull()?.let { unwritten(it, declared) }
            else -> raw.takeUnless { isDescribed(it, declared) }
        }
    }

    private fun isDescribed(rawClass: Class<*>, declared: DeclaredSchemas): Boolean =
        rawClass.isPrimitive || rawClass.isEnum || DeclaredSchemas.isOwn(rawClass) || rawClass in WireTypes.SCALARS ||
            rawClass in GENERATOR_TYPES || declared.declares(rawClass) || isWrittenAsObject(rawClass, WowJson.mapper)

    private fun describedAccessor(member: DescribedMember): AnnotatedMember? {
        val described = DescribedClass(member.declaring, Json.mapper)
        val name = member.member.name
        val field = member.field
        return described.writtenProperties.firstOrNull {
            if (field != null) it.internalName == name else it.getter?.name == name
        }?.accessor
    }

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

    private fun heldKindOf(rawClass: Class<*>): String? = when {
        !DeclaredSchemas.isOwn(rawClass) || rawClass.isEnum || PolymorphicTypes.hasTypeId(rawClass) -> null
        rawClass.isSealed || rawClass.isAnnotationPresent(Metadata::class.java) && rawClass.kotlin.isSealed ->
            "a sealed type"
        rawClass.isInterface -> "an interface"
        Modifier.isAbstract(rawClass.modifiers) -> "an abstract class"
        else -> null
    }

    private fun heldTypeStop(rawClass: Class<*>, kind: String): String =
        "Wow's JSON writes a value held as ${rawClass.name}, $kind with no type id, as the class of the value, by " +
            "that class's own properties, which ${rawClass.simpleName}'s do not say, so its schema would not be what " +
            "is written: either ${declaration(rawClass.name)} (the schema of every class it holds, each @Sensitive " +
            "value marked (x-wow-sensitive)) and give it a reader, give it a type id (@JsonTypeInfo) and the classes " +
            "it holds (@JsonSubTypes, or a sealed type's subclasses), or hold a concrete class."

    fun valueTypeStop(rawClass: Class<*>, member: ValueMember): String =
        "Jackson writes ${rawClass.name} as the value of its member $member, a ${member.typeName}, not as its own " +
            "properties or constants, so its schema would not be what is written: ${declaration(rawClass.name)}, " +
            "${marked("$member")}, and give it a reader, or hold ${member.typeName} itself."

    private fun isScalar(type: Class<*>): Boolean = type.isPrimitive || type in WireTypes.SCALARS || type.isEnum

    private fun isJackson2Tree(rawClass: Class<*>): Boolean =
        generateSequence(rawClass) { it.superclass }.any { it.name == WrittenShapes.JACKSON_2_TREE }

    fun hasOwnSerializer(rawClass: Class<*>): Boolean {
        val config = Json.mapper.serializationConfig()
        val annotations = config.classIntrospectorInstance()
            .introspectClassAnnotations(Json.mapper.typeFactory.constructType(rawClass))
        val introspector = config.annotationIntrospector
        return introspector.findSerializer(config, annotations) != null ||
            introspector.findSerializationConverter(config, annotations) != null
    }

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

    fun hasObjectIdentity(rawClass: Class<*>): Boolean {
        val config = Json.mapper.serializationConfig()
        val annotations = config.classIntrospectorInstance()
            .introspectClassAnnotations(Json.mapper.typeFactory.constructType(rawClass))
        return config.annotationIntrospector.findObjectIdInfo(config, annotations) != null
    }

    private fun hasObjectIdentity(accessor: AnnotatedMember): Boolean {
        val config = Json.mapper.serializationConfig()
        val introspector = config.annotationIntrospector
        return introspector.findObjectIdInfo(config, accessor) != null ||
            introspector.findObjectReferenceInfo(config, accessor, ObjectIdInfo.empty())?.alwaysAsId == true
    }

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

    private fun declaration(key: String): String = "declare it in wow { schemaOverrides.put(\"$key\", \"<JSON Schema>\") }"

    private fun marked(member: String): String =
        "the schema of what $member writes, each @Sensitive value it holds marked (x-wow-sensitive)"
}
