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

package me.ahoo.wow.manifest.tools.model

import tools.jackson.databind.BeanProperty
import tools.jackson.databind.JavaType
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.jsontype.TypeIdResolver
import tools.jackson.databind.jsontype.TypeSerializer
import tools.jackson.databind.jsontype.impl.ClassNameIdResolver
import tools.jackson.databind.jsontype.impl.SimpleNameIdResolver
import tools.jackson.databind.jsontype.impl.TypeNameIdResolver
import tools.jackson.databind.ser.bean.UnwrappingBeanSerializer
import tools.jackson.databind.util.NameTransformer
import kotlin.reflect.KType
import me.ahoo.wow.manifest.tools.model.WrittenNode as Node

/**
 * The part of a [walk] that is at a value written as one of several classes: a polymorphic one, its type id beside it,
 * or one of an open type, which the writer writes as each value's own class.
 */
internal class WrittenUnionWalk(private val scope: WalkScope, private val walk: WrittenModelWalk) {
    private val writing = scope.writing
    private val hierarchies = scope.hierarchies

    /**
     * The union a value of open [type] is when written as each value's class: its named subtypes (with any
     * `@JsonDeserialize(as = …)` target noted, #8096 item 2), else the class the reader reads it as. None under static
     * typing (#8096 item 4), where it is the declared type's object.
     */
    fun openUnionOf(
        type: JavaType,
        property: BeanProperty?,
        holder: JavaType?,
        static: Boolean,
        readProperty: BeanProperty?,
        kotlin: KType?,
    ): Node.Union? {
        if (static) return null
        val named = hierarchies.leavesOf(type.rawClass, property)
        val read = hierarchies.readClassesOf(type, property, holder)
        val leaves = if (named.isNotEmpty()) named else read
        if (leaves.isEmpty()) return null
        val branches = branchesOf(type, leaves, null, property, readProperty = readProperty, kotlin = kotlin)
        val readableByProperty = if (holder != null) {
            hasContentReader(readProperty?.member)
        } else {
            hasValueReader(readProperty?.member)
        }
        return Node.Union(
            type,
            null,
            branches,
            hierarchies.listedOf(type.rawClass, property),
            named.isEmpty(),
            read.singleOrNull(),
            unreadable = read.isEmpty() && !readableByProperty && isUnreadable(scope.lookups.readerOf(type, null)),
        )
    }

    /** The union a value of [type] is, [typed] its type id: each class it is written as, by its own [serializer] if any. */
    fun unionOf(
        type: JavaType,
        typed: TypeSerializer,
        owner: BeanProperty?,
        serializer: ValueSerializer<*>?,
        static: Boolean,
        readProperty: BeanProperty?,
        kotlin: KType?,
    ): Node {
        val own = serializer?.takeUnless { !static && isPlain(it, type) }
        val branchSerializer = own ?: if (static) scope.lookups.found(type, owner, content = true) else null
        val branches = branchesOf(
            type,
            hierarchies.leavesOf(type.rawClass, owner),
            typed,
            owner,
            branchSerializer,
            readProperty,
            kotlin,
        )
        val typeId = WrittenModelWalkHelpers.typeIdOf(
            scope.config,
            scope.introspector,
            type,
            typed,
            owner,
            own,
            branches
        )
        val readTypeDeser = typeDeserializerOf(type, readProperty, owner)
        val resolvedBranches = branches.map { branch ->
            val target = branch.name?.let { name ->
                askResolver(readTypeDeser?.typeIdResolver) { it.typeFromId(scope.reading, name)?.rawClass }
            }
            val branchReader = customReaderOf(branch.node.type)
            val sameCustomReader = branchReader != null && target != null &&
                branchReader == customReaderOf(writing.constructType(target))
            branch.copy(readAs = target, ownReader = sameCustomReader)
        }
        return Node.Union(
            type,
            typeId,
            resolvedBranches,
            hierarchies.listedOf(type.rawClass, owner),
            customReader = takesTypeId(type, readProperty, owner),
        )
    }

    private fun typeDeserializerOf(
        type: JavaType,
        readProperty: BeanProperty?,
        owner: BeanProperty?,
    ) = attempt {
        val config = scope.reading.config
        val introspector = scope.reading.annotationIntrospector
        val member = listOfNotNull(readProperty?.member, owner?.member)
            .firstOrNull { introspector.findPolymorphicTypeInfo(config, it) != null }
        when {
            member == null -> scope.reading.findTypeDeserializer(type)
            member.type.isContainerType || member.type.isReferenceType ->
                scope.reading.findPropertyContentTypeDeserializer(member.type, member)
            else -> scope.reading.findPropertyTypeDeserializer(type, member)
        }
    }

    private fun takesTypeId(type: JavaType, readProperty: BeanProperty?, owner: BeanProperty?): Boolean = attempt {
        val config = scope.reading.config
        val introspector = scope.reading.annotationIntrospector
        val annotated = config.classIntrospectorInstance().introspectClassAnnotations(type)
        val own = listOfNotNull(readProperty?.member, owner?.member).firstNotNullOfOrNull { member ->
            introspector.findDeserializer(config, member) ?: introspector.findContentDeserializer(config, member)
        }
        (own ?: introspector.findDeserializer(config, annotated))?.let(::takesTypeId) == true
    } == true

    private fun customReaderOf(type: JavaType): Any? = attempt {
        val config = scope.reading.config
        val introspector = scope.reading.annotationIntrospector
        val annotated = config.classIntrospectorInstance().introspectClassAnnotations(type)
        introspector.findDeserializer(config, annotated)
            ?: introspector.findDeserializationConverter(config, annotated)
    }

    /** Whether [serializer] is the one the writer has of a value of [type] itself, none of a property's own. */
    fun isPlain(serializer: ValueSerializer<*>, type: JavaType): Boolean =
        serializer is UnwrappingBeanSerializer || serializer.javaClass == scope.lookups.plainOf(type)?.javaClass

    private fun branchesOf(
        type: JavaType,
        leaves: List<Class<*>>,
        typed: TypeSerializer?,
        property: BeanProperty?,
        own: ValueSerializer<*>? = null,
        readProperty: BeanProperty? = null,
        kotlin: KType? = null,
    ): List<Node.Branch> = leaves.map { leaf ->
        // With the type's arguments bound, as a value of `Result<Money>` is an `Ok<Money>`.
        val specialized = attempt { writing.typeFactory.constructSpecializedType(type, leaf) }
            ?: writing.constructType(leaf)
        val name = idOf(typed?.typeIdResolver, leaf)
        if (leaf in scope.unwrappedClasses) {
            return@map Node.Branch(name, Node.Unknown(specialized, "", "a value that unwraps a value of its own class"))
        }
        val serializer = own ?: branchSerializerOf(leaf, specialized, property)
        val node = if (scope.unwrappedClasses.isNotEmpty()) {
            scope.unwrappedIn(scope.unwrapping, leaf) {
                branchOf(specialized, property, serializer, readProperty, kotlin)
            }
        } else {
            branchOf(specialized, property, serializer, readProperty, kotlin)
        }
        Node.Branch(name, node)
    }

    /** The id [leaf] is written with; null when only a value would tell it to a custom resolver. */
    private fun idOf(resolver: TypeIdResolver?, leaf: Class<*>): String? =
        askResolver(resolver) { it.idFromValueAndType(writing, null, leaf) }

    /**
     * What [block] learns from [resolver]. A custom one may throw [NullPointerException] or [IllegalStateException]
     * when asked for an id without a value, or for a class where it only writes ids (`TypeIdResolverBase.typeFromId`):
     * null then. From one of Jackson's own, either is a defect and propagates.
     */
    private fun <T> askResolver(resolver: TypeIdResolver?, block: (TypeIdResolver) -> T?): T? = when (resolver) {
        null -> null
        is TypeNameIdResolver, is SimpleNameIdResolver, is ClassNameIdResolver -> attempt { block(resolver) }
        else -> try {
            attempt { block(resolver) }
        } catch (_: NullPointerException) {
            null
        } catch (_: IllegalStateException) {
            null
        }
    }

    /** The runtime class's serializer as the writer finds it for [property], unwrapped where the walk is in such a value. */
    private fun branchSerializerOf(leaf: Class<*>, type: JavaType, property: BeanProperty?): ValueSerializer<*>? {
        val found = if (scope.growing.isGrowing(leaf)) null else scope.lookups.found(type, property)
        val unwrap = scope.unwrapping !== NameTransformer.NOP
        return if (unwrap && found != null && found !is UnwrappingBeanSerializer) {
            attempt { found.unwrappingSerializer(scope.unwrapping) } ?: found
        } else {
            found
        }
    }

    private fun branchOf(
        type: JavaType,
        property: BeanProperty?,
        serializer: ValueSerializer<*>?,
        readProperty: BeanProperty?,
        kotlin: KType?,
    ): Node = walk.nodeOf(type, null, property, serializer, readProperty = readProperty, kotlin = kotlin)
}
