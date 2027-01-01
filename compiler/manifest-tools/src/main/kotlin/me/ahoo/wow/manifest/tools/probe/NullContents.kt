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

package me.ahoo.wow.manifest.tools.probe

import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.wow.manifest.tools.model.KotlinArguments
import me.ahoo.wow.manifest.tools.model.KotlinHolder
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.ValueClassJson
import me.ahoo.wow.manifest.tools.model.ValueClassTypes
import me.ahoo.wow.manifest.tools.model.WalkScope
import me.ahoo.wow.manifest.tools.model.WrittenObjectWalk
import me.ahoo.wow.manifest.tools.model.WrittenShapes
import me.ahoo.wow.manifest.tools.model.attempt
import me.ahoo.wow.manifest.tools.model.convertedFrom
import me.ahoo.wow.manifest.tools.model.hasContentReader
import me.ahoo.wow.manifest.tools.model.hasValueReader
import me.ahoo.wow.manifest.tools.model.holderIncludedOf
import me.ahoo.wow.manifest.tools.model.holderReadIgnoredOf
import me.ahoo.wow.manifest.tools.model.isReadWhole
import me.ahoo.wow.manifest.tools.model.isUnreadable
import me.ahoo.wow.manifest.tools.model.membersOf
import me.ahoo.wow.manifest.tools.model.readerKindOf
import me.ahoo.wow.manifest.tools.model.refusesNullContent
import me.ahoo.wow.manifest.tools.model.settablesOf
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.deser.bean.BeanDeserializerBase
import tools.jackson.databind.deser.bean.BuilderBasedDeserializer
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.introspect.AnnotatedMethod
import tools.jackson.databind.introspect.BeanPropertyDefinition
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.util.Converter
import tools.jackson.databind.util.IgnorePropertiesUtil
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.KTypeParameter
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.full.valueParameters
import kotlin.reflect.jvm.kotlinFunction
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The build's refusal of a container whose nested `null` its class allows and Wow's JSON refuses to read back. The Kotlin
 * module refuses a `null` element of a constructor's parameter by the type of its first level alone (`List<List<T?>>`
 * holds a `List<T?>`, never null), and Jackson gives the property's one answer to every container nested in it. A
 * parameter typed by its class's type parameter (`Page<T>(val items: List<T>)`) is asked before `T` is known, so
 * `Page<String?>` is refused at its first level. Such a value is written, and then fails its replay, its snapshot's load
 * or its request.
 *
 * It is a question of what reads a value, so the readers that Jackson builds are asked, and no writer: a class or a
 * property written by a serializer of its own is read by its default reader all the same. A property is refused only
 * where its reader does refuse: a `List<String?>` reads its nulls back, and so does a `var` of the class's body, which
 * the Kotlin module does not ask about. One read by a deserializer of its own is not asked, and of a converter what that
 * takes is. A declared schema excuses none: it does not change the reader.
 *
 * States, events, commands and the requests of service routes are asked; a route's response is never read by the node.
 */
internal object NullContents {
    /**
     * How deep the containers of one property are followed: a value class may hold a list of itself, and no property
     * nests as many.
     */
    private const val DEEPEST = 16

    /** Fails on each such property of [statesAndEvents], and of [received], the commands and the route requests. */
    fun refuse(statesAndEvents: Collection<Class<*>>, received: Collection<Class<*>>) {
        val found = (foundIn(statesAndEvents, StateJson.mapper) + foundIn(received, WowJson.mapper)).distinct()
        check(found.isEmpty()) { problem(found) }
    }

    private fun foundIn(roots: Collection<Class<*>>, reader: JsonMapper): List<String> {
        val scope = WalkScope(StateJson.mapper, reader)
        return roots.distinct().flatMap { Walk(scope).of(it) }
    }

    private fun problem(found: List<String>): String =
        "Containers that may hold a null Wow's JSON does not read back: ${found.joinToString("; ")}. Jackson refuses a " +
            "null at every level of a constructor parameter's container when its first level takes none, and where that " +
            "level is a type parameter, so a value holding one is written and then fails its replay, its snapshot's " +
            "load or its request. Make the nested type non-null, hold each inner container in a class of its own " +
            "(List<Row> of Row(val cells: List<String?>)), or give the property a deserializer of its own " +
            "(@JsonDeserialize(using = …)). No schema override lets it through."

    /**
     * A value of [type] that is read at [path]: [kotlin] its Kotlin type, or that of a value it stands for, null where
     * none is known; [property] the one it is read for, whose marks its reader goes by, and [holder] the container of
     * that one it is directly in, each null for none.
     */
    private class Place(
        val type: JavaType,
        val kotlin: KType?,
        val path: String,
        val property: BeanProperty? = null,
        val holder: JavaType? = null,
    )

    /** What tells a place from another: the type, the property and where the Kotlin type's arguments take null. */
    private data class Met(val type: JavaType, val member: AnnotatedMember?, val nullable: Set<String>)

    /** One root's walk of what [scope]'s reader reads, from a type to those its deserializer goes on to. */
    private class Walk(private val scope: WalkScope) {
        private val reading = scope.reading
        private val found = mutableListOf<String>()
        private val met = HashSet<Met>()

        fun of(root: Class<*>): List<String> {
            visit(Place(reading.constructType(root), null, root.name))
            return found
        }

        private fun visit(place: Place) {
            val type = place.type
            // A type that grows ends here.
            if (type.isPrimitive || WrappedValues.isTooDeep(type)) return
            val kotlin = KotlinArguments.seenAs(type, place.kotlin)?.let(KotlinArguments::unstarred)
            if (!met.add(Met(type, place.property?.member, KotlinArguments.nullableIn(kotlin)))) return
            val content = contentOf(type)
            when {
                ValueClassTypes.isValueClass(type) -> visitHeld(place, kotlin ?: KotlinArguments.plainOf(type))
                content != null -> visit(
                    Place(
                        content,
                        KotlinArguments.contentOf(type, kotlin),
                        place.path + marksOf(type),
                        place.property,
                        type,
                    ),
                )
                else -> visitClasses(place, kotlin)
            }
        }

        /** What a container or a reference contains; null for any other, and for a class of one read by its own. */
        private fun contentOf(type: JavaType): JavaType? = when {
            type.isContainerType || type.isReferenceType -> type.contentType.takeUnless { isReadByItsOwn(type) }
            type.rawClass == Iterable::class.java -> type.findTypeParameters(Iterable::class.java).firstOrNull()
            else -> null
        }

        private fun isReadByItsOwn(type: JavaType): Boolean = WrittenShapes.isOwn(type.rawClass) &&
            ValueClassJson.isReader(reading.introspectClassAnnotations(type).getAnnotation(JsonDeserialize::class.java))

        private fun marksOf(type: JavaType): String = when {
            type.isReferenceType -> ""
            type.isMapLikeType -> "{}"
            else -> "[]"
        }

        /** What a value class holds, or what its one creator takes, where that says how it is read. */
        private fun visitHeld(place: Place, kotlin: KType?) {
            val type = place.type
            if (isReadByItsOwn(type)) {
                visitConverted(place)
                return
            }
            val creators = ValueClassJson.creatorsOf(type.rawClass)
            val creator = ValueClassJson.creatorOf(type.rawClass)
            val held = attempt {
                if (creators.isEmpty()) {
                    ValueClassTypes(reading.typeFactory).heldBy(type)
                } else {
                    creator?.let { reading.typeFactory.resolveMemberType(it.genericParameterTypes.single(), type.bindings) }
                }
            } ?: return
            val heldKotlin = if (creators.isEmpty()) kotlin else valueClassInputOf(type.rawClass, kotlin)
            visit(Place(held, heldKotlin, place.path, place.property, place.holder))
        }

        /** The value as each class it is read as, by its type id or by what its type is mapped to, and as its own. */
        private fun visitClasses(place: Place, kotlin: KType?) {
            val classes = if (place.type.isAbstract || hasTypeId(place)) classesOf(place) else emptyList()
            classes.forEach { (type, path) -> visit(Place(type, kotlin, path, place.property, place.holder)) }
            if (classes.isEmpty() || !place.type.isAbstract) visitRead(place, kotlin)
        }

        private fun classesOf(place: Place): List<Pair<JavaType, String>> {
            val raw = place.type.rawClass
            val named = scope.hierarchies.leavesOf(raw, place.property)
            val mapped = scope.hierarchies.readClassesOf(place.type, place.property, place.holder) - named.toSet()
            return named.filter { it != raw }.map { specialized(place.type, it) to "${place.path}<${it.simpleName}>" } +
                mapped.map { specialized(place.type, it) to place.path }
        }

        private fun specialized(type: JavaType, leaf: Class<*>): JavaType =
            attempt { reading.typeFactory.constructSpecializedType(type, leaf) } ?: reading.constructType(leaf)

        private fun hasTypeId(place: Place): Boolean = attempt {
            val introspector = reading.annotationIntrospector
            place.property?.member?.let { introspector.findPolymorphicTypeInfo(reading.config, it) }
                ?: introspector.findPolymorphicTypeInfo(
                    reading.config,
                    reading.introspectClassAnnotations(place.type),
                )
        } != null

        /** What the deserializer of the value goes on to; nothing of one that is the domain's own, or that is none. */
        private fun visitRead(place: Place, kotlin: KType?) {
            val raw = scope.lookups.readerOf(place.type, place.property)
            val bean = raw as? BeanDeserializerBase
            when {
                isUnreadable(raw) -> Unit
                bean == null -> visitConverted(place)
                readerKindOf(raw, bean) == Node.ReaderKind.PROPERTIES -> visitProperties(place, bean, kotlin)
                else -> visitDelegate(place, bean, kotlin)
            }
        }

        /** What the converter that the class at [place] names takes; nothing where it names none. */
        private fun visitConverted(place: Place) {
            val annotated = reading.introspectClassAnnotations(place.type)
            val converter = attempt {
                reading.annotationIntrospector.findDeserializationConverter(reading.config, annotated)
            } ?: return
            val taken = attempt {
                reading.converterInstance(annotated, converter).getInputType(reading.typeFactory)
            }
            if (taken != null && taken != place.type) {
                visit(Place(taken, converterInputKTypeOf(converter), place.path))
            }
        }

        /** What the one parameter of a delegating creator takes. */
        private fun visitDelegate(place: Place, bean: BeanDeserializerBase, kotlin: KType?) {
            val creators = bean.valueInstantiator ?: return
            val taken = creators.getDelegateType(reading.config) ?: creators.getArrayDelegateType(reading.config)
                ?: return
            val parameter = (creators.delegateCreator ?: creators.arrayDelegateCreator)
                ?.takeIf { it.parameterCount == 1 }?.getParameter(0)
            val holder = KotlinHolder(bean.valueType.rawClass, KotlinArguments.seenAs(bean.valueType, kotlin))
            visit(Place(taken, parameter?.let { holder.typeOf(listOf(it)) }, place.path))
        }

        private fun visitProperties(place: Place, bean: BeanDeserializerBase, kotlin: KType?) {
            val owner = bean.valueType
            val holder = KotlinHolder(owner.rawClass, KotlinArguments.seenAs(owner, kotlin))
            val definitions = definitionsOf(place.type, bean)
            val ignored = holderReadIgnoredOf(reading, place.property)
            val included = holderIncludedOf(reading, scope.config, scope.introspector, place.property, null)
            val settables = settablesOf(bean, owner, ignored, included)
                .filterNot { it.name.startsWith(WrittenObjectWalk.UNWRAPPED_CREATOR) }
            settables.forEach { settable ->
                val definition = definitions.firstOrNull { it.name == settable.name }
                val members = listOfNotNull(settable.member) + definition?.let(::membersOf).orEmpty()
                val value = Place(settable.type, typeOf(holder, members), "${place.path}.${settable.name}", settable)
                val named = "${owner.rawClass.name}#${definition?.internalName ?: settable.name}"
                visitValue(value, members, named, refusesNullContent(settable.metadata))
            }
            // Jackson takes a flattened value, and one whose type id stands beside it, out of what the class sets.
            val names = settables.mapTo(HashSet()) { it.name }
            definitions.filter { it.name !in names && !IgnorePropertiesUtil.shouldIgnore(it.name, ignored, included) }
                .filter(::isReadApart)
                .forEach { definition ->
                    val member = attempt { definition.mutator } ?: return@forEach
                    val members = listOf(member) + membersOf(definition)
                    val value = Place(readTypeOf(member), typeOf(holder, members), "${place.path}.${definition.name}")
                    val named = "${owner.rawClass.name}#${definition.internalName}"
                    visitValue(value, members, named, refusesNullContent(definition.metadata))
                }
            visitEntries(place, bean, holder)
        }

        /** The value of a property, [named] so, that is set by the first of [members], and [refuses] a null or not. */
        private fun visitValue(value: Place, members: List<AnnotatedMember>, named: String, refuses: Boolean) {
            val member = members.firstOrNull()
            if (isReadWhole(reading, member, value.type)) {
                val conv = member?.let {
                    attempt { reading.annotationIntrospector.findDeserializationConverter(reading.config, it) }
                }
                convertedFrom(reading, member)?.let {
                    visit(Place(it, converterInputKTypeOf(conv), value.path))
                }
                return
            }
            val content = if (refuses) nullIn(value.kotlin, depth = 0) else null
            if (content != null) found += "${value.path} ($named: ${value.kotlin} holds $content)"
            visit(value)
        }

        /** What the any-setter of [bean] takes for each name the class does not have. */
        private fun visitEntries(place: Place, bean: BeanDeserializerBase, holder: KotlinHolder) {
            if (!bean.hasAnySetter()) return
            val setter = WrittenObjectWalk.anySetterMemberOf(reading, place.type, bean) ?: return
            if (hasValueReader(setter) || hasContentReader(setter)) return
            val value = AnySetterValues.anyValueTypeOf(reading, setter) ?: return
            val kotlin = holder.resolved(AnySetterValues.anyValueKTypeOf(bean.valueType, setter))
            visit(Place(value, kotlin, "${place.path}{}"))
        }

        /** The properties Jackson describes of the class [bean] sets: a builder's, where it reads by one. */
        private fun definitionsOf(type: JavaType, bean: BeanDeserializerBase): List<BeanPropertyDefinition> = attempt {
            val description = if (bean is BuilderBasedDeserializer) {
                reading.introspectBeanDescriptionForBuilder(bean.valueType, reading.introspectBeanDescription(type))
            } else {
                reading.introspectBeanDescription(bean.valueType)
            }
            description.findProperties()
        }.orEmpty()

        private fun isReadApart(definition: BeanPropertyDefinition): Boolean = membersOf(definition).any { member ->
            member.getAnnotation(JsonUnwrapped::class.java)?.enabled == true ||
                member.getAnnotation(JsonTypeInfo::class.java)?.include == JsonTypeInfo.As.EXTERNAL_PROPERTY
        }

        private fun readTypeOf(member: AnnotatedMember): JavaType =
            if (member is AnnotatedMethod && member.parameterCount > 0) member.getParameterType(0) else member.type

        /** What [holder] has one of [members] take, the first it can tell of: the reader's own comes first. */
        private fun typeOf(holder: KotlinHolder, members: List<AnnotatedMember>): KType? =
            members.firstNotNullOfOrNull { holder.typeOf(listOf(it)) }
                ?: members.firstNotNullOfOrNull { holder.resolved(takenBy(it)) }

        /** What [member] takes, where it is a function of a Kotlin class that sets one value and is no property's. */
        private fun takenBy(member: AnnotatedMember): KType? = (member as? AnnotatedMethod)
            ?.takeIf { it.parameterCount == 1 && it.declaringClass.isAnnotationPresent(Metadata::class.java) }
            ?.let { setter ->
                KotlinArguments.reflected { setter.annotated.kotlinFunction?.valueParameters?.singleOrNull()?.type }
            }

        /** The first type that takes null of what a container or a reference [kotlin] contains, at any level. */
        private fun nullIn(kotlin: KType?, depth: Int): KType? {
            if (kotlin == null || depth > DEEPEST) return null
            val raw = (kotlin.classifier as? KClass<*>)?.javaObjectType ?: return null
            if (isReadByItsOwn(reading.constructType(raw))) return null
            if (raw.isAnnotationPresent(JvmInline::class.java)) {
                return nullIn(valueClassInputOf(raw, kotlin), depth + 1)
            }
            if (CONTAINERS.none { it.isAssignableFrom(raw) } && !raw.isArray) return null
            val content = KotlinArguments.contentOf(reading.constructType(raw), KotlinArguments.unstarred(kotlin))
                ?: return null
            return if (KotlinMembers.takesNull(content)) content else nullIn(content, depth + 1)
        }

        private fun valueClassInputOf(raw: Class<*>, kotlin: KType?): KType? {
            val creators = ValueClassJson.creatorsOf(raw)
            val bindings = KotlinArguments.bindingsOf(raw.kotlin, kotlin)
            val primary = {
                raw.kotlin.primaryConstructor?.parameters?.singleOrNull()?.type
                    ?.let { KotlinArguments.resolved(it, bindings) }
            }
            if (creators.isEmpty()) return KotlinArguments.reflected(primary)
            val creator = ValueClassJson.creatorOf(raw) ?: return null
            return KotlinArguments.reflected {
                val fn = creator.kotlinFunction ?: return@reflected primary()
                val extra = buildMap {
                    putAll(bindings)
                    kotlin?.let { k ->
                        fn.returnType.arguments.zip(k.arguments).forEach { (ret, actual) ->
                            val param = ret.type?.classifier as? KTypeParameter
                            val given = actual.type
                            if (param != null && given != null) put(param, given)
                        }
                    }
                }
                fn.valueParameters.singleOrNull()?.type?.let { KotlinArguments.resolved(it, extra) }
            }
        }

        private fun converterInputKTypeOf(converter: Any?): KType? {
            val raw = (converter as? Class<*>) ?: converter?.javaClass ?: return null
            return KotlinArguments.supertypeOf(raw, Converter::class.java)?.arguments?.firstOrNull()?.type
        }
    }

    private val CONTAINERS: List<Class<*>> =
        listOf(Iterable::class.java, Map::class.java, Optional::class.java, AtomicReference::class.java)
}
