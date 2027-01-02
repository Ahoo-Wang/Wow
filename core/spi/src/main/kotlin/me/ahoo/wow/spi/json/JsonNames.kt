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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonTypeInfo
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.ser.bean.BeanSerializerBase
import tools.jackson.databind.util.ClassUtil
import java.lang.reflect.Modifier
import java.lang.reflect.Type
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The names that the types [mapper] reads JSON into declare: each property's, its aliases, and the property and the
 * wrappers of a type id; and the names of the properties it writes ([writtenOf]). An error shows these alone: any other
 * name is the caller's data, a map's key say.
 *
 * Some names of a type's own stay `{key}` on purpose: a computed or read-only property given twice, the names of a
 * class read through a builder, `@JsonUnwrapped` names under a prefix, and names that only a converter accepts.
 */
internal class JsonNames(private val mapper: JsonMapper) {
    private val declared = ConcurrentHashMap<JavaType, Set<String>>()
    private val declaredByConfig = IdentityHashMap<DeserializationConfig, ConcurrentHashMap<JavaType, Set<String>>>()
    private val declaredByConfigCount = AtomicInteger()
    private val written = ConcurrentHashMap<JavaType, Set<String>>()

    /** The names, in lower case, that [type] and the types its values are made of declare. */
    fun of(type: Type): Set<String> {
        val root = mapper.constructType(type)
        return declared[root] ?: Walk(mapper._deserializationContext()).from(root).also {
            if (declared.size < MAX_TYPES) declared[root] = it
        }
    }

    /**
     * The names, in lower case, that [type] and its values declare under [context], used when a failure came from a
     * mapper configured differently from [mapper] (a host's own naming strategy or mix-ins, say). They are kept for
     * that very configuration, apart from those of [mapper].
     */
    fun of(type: Type, context: DeserializationContext): Set<String> {
        val config = context.config
        if (config === mapper.deserializationConfig()) return of(type)
        val root = context.constructType(type)
        val byType = synchronized(declaredByConfig) { declaredByConfig[config] }
        byType?.get(root)?.let { return it }
        val found = Walk(context).from(root)
        if (declaredByConfigCount.get() < MAX_TYPES) {
            val bucket = byType ?: synchronized(declaredByConfig) {
                declaredByConfig.getOrPut(config) { ConcurrentHashMap() }
            }
            if (bucket.putIfAbsent(root, found) == null) declaredByConfigCount.incrementAndGet()
        }
        return found
    }

    /**
     * The names, in lower case, of the properties Jackson's own serializer writes of [type], a computed one's too; none
     * where another serializer writes it: a map's, a tree's, or one the class names itself.
     */
    fun writtenOf(type: Type): Set<String> {
        val root = mapper.constructType(type)
        return written[root] ?: propertiesOf(root).also {
            if (written.size < MAX_TYPES) written[root] = it
        }
    }

    /** What [writtenOf] keeps of [root]; a class Jackson cannot write declares nothing known: its names stay data. */
    private fun propertiesOf(root: JavaType): Set<String> {
        val serializer = try {
            mapper._serializationContext().findValueSerializer(root) as? BeanSerializerBase ?: return emptySet()
        } catch (_: JacksonException) {
            return emptySet()
        } catch (_: IllegalArgumentException) {
            return emptySet()
        }
        return serializer.properties().asSequence().mapTo(HashSet()) { it.name.lowercase(Locale.ROOT) }
    }

    /** One walk over the types a value is made of, each once; those past [MAX_WALK] declare nothing. */
    private class Walk(private val context: DeserializationContext) {
        private val config = context.config
        private val introspector = config.annotationIntrospector
        private val names = HashSet<String>()
        private val met = HashSet<JavaType>()
        private val left = ArrayDeque<JavaType>()

        fun from(root: JavaType): Set<String> {
            reach(root)
            while (left.isNotEmpty()) {
                visitOrSkip(left.removeFirst())
            }
            return names.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        }

        /** Visits [type]; a class Jackson cannot describe declares nothing known, so its names stay data. */
        private fun visitOrSkip(type: JavaType): Boolean = try {
            visit(type)
            true
        } catch (_: JacksonException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }

        private fun reach(type: JavaType) {
            if (met.size < MAX_WALK && met.add(type)) left += type
        }

        private fun visit(type: JavaType) {
            val raw = type.rawClass
            val annotated = context.introspectClassAnnotations(type)
            visitSubtypes(annotated, type)
            reach(introspector.refineDeserializationType(config, annotated, type))
            when {
                type.isContainerType || type.isReferenceType -> reach(type.contentType)
                raw.isAnnotationPresent(JvmInline::class.java) -> heldBy(type)?.let(::reach)
                type.isPrimitive || type.isEnumType || JsonNode::class.java.isAssignableFrom(raw) -> Unit
                // Jackson reads an `Iterable`'s elements and a `Map.Entry`'s value, neither a container to it.
                ClassUtil.isJDKClass(raw) -> type.bindings.typeParameters.lastOrNull()?.let(::reach)
                introspector.findPOJOBuilder(config, annotated) == null -> visitProperties(type)
            }
        }

        /** What [type], a value class, is read as: its single `@JsonCreator`'s parameter, or its single field. */
        private fun heldBy(type: JavaType): JavaType? {
            val creators = type.rawClass.declaredMethods.filter { method ->
                method.getAnnotation(JsonCreator::class.java)?.let { it.mode != JsonCreator.Mode.DISABLED } == true
            }
            val held = when (creators.size) {
                0 -> type.rawClass.declaredFields.single { !Modifier.isStatic(it.modifiers) }.genericType
                1 -> creators.single().genericParameterTypes.singleOrNull() ?: return null
                else -> return null
            }
            return config.typeFactory.resolveMemberType(held, type.bindings)
        }

        private fun visitProperties(type: JavaType) {
            val described = context.introspectBeanDescription(type)
            // The names a `@JsonAnySetter` takes are data; what it takes under them is read as a type all the same.
            described.findAnySetterAccessor()?.let { setter ->
                reach((setter as? AnnotatedMethod)?.run { getParameterType(parameterCount - 1) } ?: setter.type)
            }
            described.findProperties()
                .filter { it.isReadUnder(config) }
                .forEach { property ->
                    val member = property.primaryMember
                    if (introspector.hasAnySetter(config, member) != true) {
                        names += property.name
                        property.findAliases().mapTo(names) { it.simpleName }
                    }
                    val held = introspector.refineDeserializationType(config, member, property.primaryType)
                    visitSubtypes(
                        member,
                        if (held.isContainerType || held.isReferenceType) held.contentType else held,
                    )
                    reach(held)
                }
        }

        /** The type id that [annotated], a class or a property, says a [base] has, and the subtypes it may tell. */
        private fun visitSubtypes(annotated: Annotated, base: JavaType) {
            val info = introspector.findPolymorphicTypeInfo(config, annotated) ?: return
            if (info.idType == JsonTypeInfo.Id.NONE) return
            val listed = config.subtypeResolver
                .collectAndResolveSubtypesByTypeId(config, annotated as? AnnotatedMember, base)
            info.propertyName?.let(names::add)
            if (info.inclusionType == JsonTypeInfo.As.WRAPPER_OBJECT) listed.mapNotNullTo(names) { it.name }
            (listed.map { it.type } + listOfNotNull(info.defaultImpl)).filter(base.rawClass::isAssignableFrom)
                .forEach { reach(context.constructSpecializedType(base, it)) }
        }
    }

    private companion object {
        /** About the most types each cache keeps, far past a service's: lookups at once may each pass it by one. */
        const val MAX_TYPES = 4096

        /** The most types one walk visits: a generic class may hold itself with other type arguments without end. */
        const val MAX_WALK = 256
    }
}

/**
 * Whether [this] property of a deserialization description is read under [config]: through a constructor parameter, a
 * setter or a field (a private one beside its getter too, which `couldDeserialize()` does not count), by merging into
 * what its getter gives (`@JsonMerge`), or—when [config] enables [MapperFeature.USE_GETTERS_AS_SETTERS]—into a
 * getter-only `Collection` or `Map`.
 */
internal fun BeanPropertyDefinition.isReadUnder(config: DeserializationConfig): Boolean =
    hasConstructorParameter() ||
        hasSetter() ||
        hasField() ||
        hasGetter() && (
            metadata.mergeInfo != null ||
                config.isEnabled(MapperFeature.USE_GETTERS_AS_SETTERS) &&
                (primaryType.isCollectionLikeType || primaryType.isMapLikeType)
            )
