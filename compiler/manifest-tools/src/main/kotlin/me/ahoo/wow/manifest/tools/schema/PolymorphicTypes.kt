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
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.github.victools.jsonschema.generator.CustomDefinition
import com.github.victools.jsonschema.generator.CustomDefinitionProviderV2
import com.github.victools.jsonschema.generator.MemberScope
import com.github.victools.jsonschema.generator.SchemaGenerationContext
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder
import com.github.victools.jsonschema.generator.SchemaKeyword
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenPlaces
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.introspect.AnnotatedMember
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.lang.reflect.Modifier

/**
 * The classes Wow's JSON writes a value of a polymorphic type as, a type with a type id (`@JsonTypeInfo`, on it or, as
 * Jackson finds it, on any of its supertypes: [idOwnerOf]), so that a schema describes each of them (#7299):
 *
 * - a type that lists its subtypes (`@JsonSubTypes`): those, as the generator reads them;
 * - a sealed type that lists none, a Kotlin sealed class or interface or a Java sealed class or interface, its type id
 *   its own or inherited: its concrete subclasses at any depth, an `object` among them, as Wow's mapper finds them (the
 *   Kotlin module reads a Kotlin type's sealed subclasses, Jackson a Java type's permitted ones) and names each
 *   (`@JsonTypeName`, else its class's name without its package, `Outer$Inner`), which the generator's Jackson module
 *   writes as its discriminator;
 * - a final class: itself, its type id beside its properties, as the Jackson module writes it (finding the type id
 *   where Jackson does, [TypeIdContext]);
 * - any other, an open or abstract class or an interface that lists no subtypes of its own: none the build can know,
 *   since Jackson writes the class of each value. A schema of the base alone would make a masked read prune every
 *   property of a subtype, and an open one could not mask a `@Sensitive` field of a subtype it does not name, so the
 *   build refuses such a type ([problems]), and a sealed one with a subclass that is open (not final, not sealed), and a
 *   type whose type id no schema can name (a use other than `NAME` or `CLASS`, or an `EXTERNAL_PROPERTY`). So does a
 *   property that declares a type id itself and lists no subtypes, which the generator describes as its declared type
 *   alone, and any subtype that Wow's JSON reads under more than one type id (such as `@JsonSubTypes.Type(names = …)`
 *   or listing one class under two names, #11116), since a schema describes only the single id Jackson writes.
 *
 * A type with no type id, whose class Jackson writes no id of, is not one: an interface, an abstract class or a sealed
 * type held so stops the generation where the generator meets it ([SchemaOverrides]).
 */
internal object PolymorphicTypes {
    private val NAMED_IDS = setOf(JsonTypeInfo.Id.NAME, JsonTypeInfo.Id.CLASS)

    /**
     * The class that declares the type id of [type], found as Jackson finds a class annotation: on [type], else on its
     * interfaces, each before its own superinterfaces, else on its superclass, in the same order; null for none.
     */
    fun idOwnerOf(type: Class<*>): Class<*>? =
        supertypesOf(type).firstOrNull { it.isAnnotationPresent(JsonTypeInfo::class.java) }

    private fun supertypesOf(type: Class<*>): Sequence<Class<*>> = sequence {
        yield(type)
        type.interfaces.forEach { yieldAll(supertypesOf(it)) }
        type.superclass?.let { yieldAll(supertypesOf(it)) }
    }

    /** The type id Jackson writes [type] with, its own or inherited; null when it has none, or `NONE`. */
    private fun typeIdOf(type: Class<*>): JsonTypeInfo? =
        idOwnerOf(type)?.getAnnotation(JsonTypeInfo::class.java)?.takeIf { it.use != JsonTypeInfo.Id.NONE }

    /** Whether Jackson writes [type] with a type id, its own or inherited, of a use other than `NONE`. */
    fun hasTypeId(type: Class<*>): Boolean = typeIdOf(type) != null

    /** Whether [type] lists its subtypes (`@JsonSubTypes`). */
    fun listsSubtypes(type: Class<*>): Boolean = type.isAnnotationPresent(JsonSubTypes::class.java)

    /** Whether no class extends [type]: a final class, a Kotlin `object` or data class, a Java record. */
    private fun isFinal(type: Class<*>): Boolean = !type.isInterface && Modifier.isFinal(type.modifiers)

    /** Whether no schema can name a subclass by [typeId]. */
    private fun isUnnamed(typeId: JsonTypeInfo): Boolean =
        typeId.use !in NAMED_IDS || typeId.include == JsonTypeInfo.As.EXTERNAL_PROPERTY

    /** The direct subclasses of the sealed [type], as Wow's mapper finds them; none for a type that is not sealed. */
    private fun sealedSubclasses(type: Class<*>): List<Class<*>> = when {
        type.isAnnotationPresent(Metadata::class.java) -> type.kotlin.sealedSubclasses.map { it.java }
        type.isSealed -> type.permittedSubclasses.orEmpty().toList()
        else -> emptyList()
    }

    /** The subclasses of the sealed [type] a value is written as: the subclasses of a sealed subclass, at any depth. */
    private fun leavesOf(type: Class<*>): List<Class<*>> = sealedSubclasses(type).flatMap { subclass ->
        if (sealedSubclasses(subclass).isEmpty()) listOf(subclass) else leavesOf(subclass)
    }.distinct()

    /**
     * The classes a value of [type] is written as when it is a sealed type of a type id, its own or inherited, that lists
     * no subtypes, a schema of which [problemOf] finds nothing to refuse; null for any other type.
     */
    fun sealedAlternatives(type: Class<*>): List<Class<*>>? = when {
        typeIdOf(type) == null || listsSubtypes(type) || isFinal(type) -> null
        // A type of a type id that lists no subtypes, is not final and has no problem is a sealed one with leaves.
        else -> leavesOf(type).takeIf { problemOf(type) == null }
    }

    /**
     * Registers polymorphic schema generation on [builder], ahead of the Jackson module's own resolution:
     * - a polymorphic property is its type's own target (including classes in [declared], so `wow { schemaOverrides }`
     *   stands for the class rather than letting the Jackson module expand subtypes per property, #7873);
     * - a sealed type's alternatives come from [sealedAlternatives], and an open class that lists itself among its
     *   `@JsonSubTypes` is described with its own object definition and discriminator without recursing (#7872);
     * - every polymorphic definition carries `x-wow-class` from [classOf].
     */
    fun applyTo(
        builder: SchemaGeneratorConfigBuilder,
        declared: Set<String>,
        classOf: (ResolvedType) -> String,
    ) {
        val provider = Definitions(declared, classOf)
        builder.forFields().withTargetTypeOverridesResolver(provider::declared)
        builder.forMethods().withTargetTypeOverridesResolver(provider::declared)
        builder.forTypesInGeneral().withSubtypeResolver { type, _ -> provider.subtypes(type) }
        builder.forTypesInGeneral().withCustomDefinitionProvider(provider)
    }

    private class Definitions(
        private val declared: Set<String>,
        private val classOf: (ResolvedType) -> String,
    ) : CustomDefinitionProviderV2 {
        private val selfAsObject = mutableSetOf<Class<*>>()

        private fun isPolymorphicTarget(type: Class<*>): Boolean =
            listsSubtypes(type) || sealedAlternatives(type) != null

        private fun isPolymorphic(type: Class<*>): Boolean = type.name !in declared && isPolymorphicTarget(type)

        fun declared(member: MemberScope<*, *>): List<ResolvedType>? =
            listOf(member.type).takeIf { isPolymorphicTarget(member.type.erasedType) }

        fun subtypes(type: ResolvedType): List<ResolvedType>? =
            if (type.erasedType in selfAsObject) emptyList() else null

        override fun provideCustomSchemaDefinition(type: ResolvedType, context: SchemaGenerationContext): CustomDefinition? {
            val raw = type.erasedType
            if (!isPolymorphic(raw)) {
                return null
            }
            val alternatives = sealedAlternatives(raw)
            val selfListed = if (alternatives == null) selfListedEntries(raw) else null
            val definition = when {
                alternatives != null -> alternativesNode(alternatives.size, context) {
                    alternatives.forEach { add(context.createDefinitionReference(subtypeOf(type, it, context))) }
                }

                selfListed != null -> selfListedDefinition(type, selfListed, context)
                else -> context.createStandardDefinition(type, this)
            }
            definition.put(WireTypes.CLASS_KEYWORD, classOf(type))
            return CustomDefinition(
                definition,
                CustomDefinition.DefinitionType.STANDARD,
                CustomDefinition.AttributeInclusion.NO,
            )
        }

        private fun alternativesNode(
            size: Int,
            context: SchemaGenerationContext,
            populate: ArrayNode.() -> Unit,
        ): ObjectNode = context.generatorConfig.createObjectNode().apply {
            putArray(if (size == 1) "allOf" else "anyOf").populate()
        }

        private fun selfListedDefinition(
            type: ResolvedType,
            entries: List<JsonSubTypes.Type>,
            context: SchemaGenerationContext,
        ): ObjectNode = alternativesNode(entries.size, context) {
            val raw = type.erasedType
            val className = classOf(type)
            entries.forEach { entry ->
                val subtype = entry.value.java
                add(
                    if (subtype == raw) {
                        wrapSelfAlternative(raw, entry.name, selfObject(type, context), className, context)
                    } else {
                        context.createDefinitionReference(subtypeOf(type, subtype, context))
                    },
                )
            }
        }

        private fun selfObject(type: ResolvedType, context: SchemaGenerationContext): ObjectNode {
            val raw = type.erasedType
            val added = selfAsObject.add(raw)
            return try {
                context.createStandardDefinitionReference(type, this)
            } finally {
                if (added) selfAsObject.remove(raw)
            }
        }

        private fun subtypeOf(type: ResolvedType, subclass: Class<*>, context: SchemaGenerationContext): ResolvedType =
            try {
                context.typeContext.resolveSubtype(type, subclass)
            } catch (_: IllegalArgumentException) {
                context.typeContext.resolve(subclass)
            }
    }

    /**
     * The `@JsonSubTypes` entries of [type] when [type] lists itself among them, in declaration order; null otherwise.
     */
    private fun selfListedEntries(type: Class<*>): List<JsonSubTypes.Type>? =
        type.getAnnotation(JsonSubTypes::class.java)?.value?.toList()
            ?.takeIf { entries -> entries.any { it.value.java == type } }

    /**
     * Wraps [selfSchema] (the standard object definition of [type]) with the `@JsonTypeInfo` discriminator Jackson
     * writes for [type] itself, matching the Jackson schema module's wrapping of any other listed subtype (#7872).
     */
    private fun wrapSelfAlternative(
        type: Class<*>,
        explicitName: String,
        selfSchema: ObjectNode,
        className: String,
        context: SchemaGenerationContext,
    ): ObjectNode {
        val typeId = typeIdOf(type) ?: return selfSchema
        val identifier = typeIdentifierOf(type, typeId, explicitName)
        val wrapped = when (typeId.include) {
            JsonTypeInfo.As.WRAPPER_ARRAY -> wrapWrapperArray(identifier, selfSchema, context)
            JsonTypeInfo.As.WRAPPER_OBJECT -> wrapWrapperObject(identifier, selfSchema, context)
            else -> wrapProperty(type, typeId, identifier, selfSchema, context)
        }
        wrapped.put(WireTypes.CLASS_KEYWORD, className)
        return wrapped
    }

    private fun typeIdentifierOf(type: Class<*>, typeId: JsonTypeInfo, explicitName: String): String =
        if (typeId.use == JsonTypeInfo.Id.CLASS) {
            type.name
        } else {
            explicitName.ifEmpty {
                val serialization = StateJson.mapper._serializationContext()
                serialization.annotationIntrospector
                    .findTypeName(serialization.config, serialization.introspectClassAnnotations(type))
                    .orEmpty()
                    .ifEmpty { type.name.substringAfterLast('.') }
            }
        }

    private fun wrapWrapperArray(
        identifier: String,
        selfSchema: ObjectNode,
        context: SchemaGenerationContext,
    ): ObjectNode = context.generatorConfig.createObjectNode().apply {
        put(context.getKeyword(SchemaKeyword.TAG_TYPE), context.getKeyword(SchemaKeyword.TAG_TYPE_ARRAY))
        val prefixItems = withArray(context.getKeyword(SchemaKeyword.TAG_PREFIX_ITEMS))
        prefixItems.addObject()
            .put(context.getKeyword(SchemaKeyword.TAG_TYPE), context.getKeyword(SchemaKeyword.TAG_TYPE_STRING))
            .put(context.getKeyword(SchemaKeyword.TAG_CONST), identifier)
        prefixItems.add(selfSchema)
    }

    private fun wrapWrapperObject(
        identifier: String,
        selfSchema: ObjectNode,
        context: SchemaGenerationContext,
    ): ObjectNode = context.generatorConfig.createObjectNode().apply {
        put(context.getKeyword(SchemaKeyword.TAG_TYPE), context.getKeyword(SchemaKeyword.TAG_TYPE_OBJECT))
        putObject(context.getKeyword(SchemaKeyword.TAG_PROPERTIES)).set(identifier, selfSchema)
        withArray(context.getKeyword(SchemaKeyword.TAG_REQUIRED)).add(identifier)
    }

    private fun wrapProperty(
        type: Class<*>,
        typeId: JsonTypeInfo,
        identifier: String,
        selfSchema: ObjectNode,
        context: SchemaGenerationContext,
    ): ObjectNode = context.generatorConfig.createObjectNode().apply {
        val property = typeId.property.ifEmpty { typeId.use.defaultPropertyName }
        val parts = withArray(context.getKeyword(SchemaKeyword.TAG_ALLOF))
        parts.add(selfSchema)
        val discriminator = parts.addObject()
        discriminator.put(context.getKeyword(SchemaKeyword.TAG_TYPE), context.getKeyword(SchemaKeyword.TAG_TYPE_OBJECT))
        discriminator.putObject(context.getKeyword(SchemaKeyword.TAG_PROPERTIES))
            .putObject(property)
            .put(context.getKeyword(SchemaKeyword.TAG_CONST), identifier)
        if (type != typeId.defaultImpl.java) {
            discriminator.withArray(context.getKeyword(SchemaKeyword.TAG_REQUIRED)).add(property)
        }
    }

    /**
     * The subtypes Wow's JSON writes a value of [type] as, that a walk of what it writes visits ([WrittenPlaces]): a
     * Kotlin or Java sealed type's subclasses, and those its `@JsonSubTypes` lists.
     */
    fun subtypesOf(type: Class<*>): List<Class<*>> {
        val listed = type.getAnnotation(JsonSubTypes::class.java)?.value?.map { it.value.java }.orEmpty()
        return (sealedSubclasses(type) + listed).distinct()
    }

    /** Why no schema can describe what Wow's JSON writes of [type]; null when one can, or it has no type id. */
    fun problemOf(type: Class<*>): String? {
        val owner = idOwnerOf(type) ?: return null
        val typeId = typeIdOf(type) ?: return null
        val declared = if (owner == type) {
            "it declares a type id (@JsonTypeInfo)"
        } else {
            "it has the type id ${owner.name} declares (@JsonTypeInfo)"
        }
        // Jackson writes a value through this type's id, whatever ids its listed subtypes declare (#7524).
        val unnamed = unnamedOf(typeId).takeIf { isUnnamed(typeId) }
        if (listsSubtypes(type) || isFinal(type)) return unnamed
        val leaves = leavesOf(type)
        val open = leaves.firstOrNull { !isFinal(it) }
        return when {
            leaves.isEmpty() ->
                "$declared and lists no subtypes of its own, so Jackson writes the class of each value, which this " +
                    "build cannot know"

            open != null ->
                "its subclass ${open.name} is not final and not sealed, so the classes its values are written as " +
                    "cannot be known"

            else -> unnamed
        }
    }

    /** Why no schema can name a subclass by [typeId]. */
    private fun unnamedOf(typeId: JsonTypeInfo): String =
        "its type id (use = ${typeId.use}, include = ${typeId.include}) is one no schema can name: declare use = NAME " +
            "or CLASS"

    /**
     * Why the property of [step], one that declares a type id itself ([WrittenPlaces.Step.typeId]), cannot be described:
     * the generator describes it as its declared type alone, unless it lists its subtypes or its type is a final class.
     */
    private fun propertyProblemOf(step: WrittenPlaces.Step): String? {
        val typeId = step.typeId?.takeIf { it.use != JsonTypeInfo.Id.NONE } ?: return null
        if (isUnnamed(typeId)) return unnamedOf(typeId)
        if (step.listsSubtypes || isFinal(step.type)) return null
        return "the property declares a type id (@JsonTypeInfo) itself and lists no subtypes, which the generator " +
            "describes as its declared type alone: declare the type id and its subtypes on the type"
    }

    /**
     * Any subtype Jackson's deserializer subtype resolver maps to more than one distinct type id at [path] (for
     * `use = NAME` on [member] or [type], e.g. `@JsonSubTypes.Type(names = …)` or listing one class under two names):
     * a schema describes only the single id Jackson writes (#11116).
     */
    fun multiTypeIdProblemsFor(
        type: Class<*>,
        member: AnnotatedMember?,
        path: String,
        subtype: Boolean,
        content: Boolean,
    ): List<String> {
        val config = StateJson.mapper.deserializationConfig()
        val introspector = config.annotationIntrospector
        val propTypeId = member?.let { introspector.findPolymorphicTypeInfo(config, it) }
        val target: Class<*>
        val resolved = if (propTypeId != null) {
            if (propTypeId.idType != JsonTypeInfo.Id.NAME) return emptyList()
            val declared = member.type
            val base = if (declared.isContainerType || declared.isReferenceType) declared.contentType else declared
            target = base.rawClass
            config.subtypeResolver.collectAndResolveSubtypesByTypeId(config, member, base)
        } else if (!subtype && !content) {
            target = type
            val annotated = config.classIntrospectorInstance()
                .introspectClassAnnotations(StateJson.mapper.constructType(type))
            if (introspector.findPolymorphicTypeInfo(config, annotated)?.idType != JsonTypeInfo.Id.NAME) {
                return emptyList()
            }
            config.subtypeResolver.collectAndResolveSubtypesByTypeId(config, annotated)
        } else {
            return emptyList()
        }
        return resolved
            .filter { target.isAssignableFrom(it.type) }
            .groupBy({ it.type }, { it.name })
            .mapNotNull { (sub, names) ->
                val ids = names.filterNotNull().distinct()
                if (ids.size > 1) {
                    "$path (${sub.name}): Wow's JSON reads it under more than one type id " +
                        "(${ids.joinToString(", ")}), and a schema describes only the one it writes: " +
                        "give it one name in @JsonSubTypes.Type or @JsonTypeName without names " +
                        "(for stored events use @Revision and @Upgrade; for state use a state revision)"
                } else {
                    null
                }
            }
    }

    /**
     * Where the [roots], the classes a fragment refers to, hold a polymorphic type no schema can describe
     * ([problemOf]), or a subtype read under more than one type id ([multiTypeIdProblemsFor]), anywhere in what Wow's
     * JSON writes of them, each named by its path and the class; a class or a property whose schema the module
     * declares ([declared], the keys of `wow { schemaOverrides }`) is not looked into.
     */
    fun problems(
        roots: Collection<Class<*>>,
        declared: Set<String>,
        models: WrittenModels,
    ): List<String> = buildList {
        val walk = WrittenPlaces(models) { step ->
            (step.type.name in declared || step.property in declared).also { skipped ->
                if (!skipped) {
                    (propertyProblemOf(step) ?: problemOf(step.type))?.let {
                        add("${step.path} (${step.type.name}): $it")
                    }
                    addAll(multiTypeIdProblemsFor(step.type, step.member, step.path, step.subtype, step.content))
                }
            }
        }
        roots.distinct().forEach(walk::walk)
    }.distinct()

    /** The failure of [problems], naming each and the three ways out. */
    fun problem(problems: List<String>): String =
        "Polymorphic types no schema can describe: ${problems.joinToString("; ")}. Declare the classes a value is " +
            "written as with @JsonSubTypes, make the type a sealed class or interface, or declare its schema in " +
            "wow { schemaOverrides.put(\"<the class's binary name>\", \"<JSON Schema>\") }."
}
