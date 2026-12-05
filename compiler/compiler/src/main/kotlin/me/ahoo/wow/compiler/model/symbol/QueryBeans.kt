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

package me.ahoo.wow.compiler.model.symbol

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.Modifier
import tools.jackson.databind.annotation.JsonNaming

/**
 * The classes and properties a module names as query leaves, `wow { queryLeaves }` and the keys of
 * `wow { schemaOverrides }`, which the Gradle plugin passes as the KSP option `wow.query.leaves`: a class by its JVM
 * binary name, a property as the binary name of a class that declares it, `#` and its declared name
 * (`sample.Order#extra`), as `schemaOverrides` keys them. No path continues into a class named, nor below a property
 * named; each keeps its own constant. A class whose schema a module declares is described by that schema, which the
 * compiler does not read: so it is a leaf too.
 */
internal class QueryLeaves(keys: Collection<String>) {
    private val classes: Set<String> = keys.filterNot { PROPERTY in it }.toSet()
    private val properties: Set<String> = keys.filter { PROPERTY in it }.toSet()

    /** Whether [type] is named. */
    fun named(type: KSClassDeclaration): Boolean = type.binaryName() in classes

    /** Whether the property [name] of one of [declaring] (its owner and the classes declaring it) is named. */
    fun named(declaring: Collection<KSDeclaration>, name: String): Boolean =
        declaring.any { "${it.binaryName()}$PROPERTY$name" in properties }

    companion object {
        private const val PROPERTY = "#"

        /** The leaves the KSP option [option] lists, comma-separated; none when it is absent or blank. */
        fun parse(option: String?): QueryLeaves =
            QueryLeaves(option.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty))
    }
}

/** Where a member's annotation stands, which decides whether the compiler reads a name there. */
internal enum class AnnotationPlace {
    /** The class or a supertype. */
    CLASS,

    /** The property, its field, its getter, the primary constructor's parameter, a Java getter: names are read here. */
    NAMED,

    /** A setter, Kotlin's or a bean setter function (a Java bean's `setCity`), and its parameter. */
    SETTER,

    /**
     * A parameter of a constructor or a function, other than the primary constructor's of the class declaring the
     * property, that Jackson may link to the property of its name as a creator's (`parameterSites`, `annotationSites`).
     */
    PARAMETER,

    /** A function. */
    FUNCTION,
}

/**
 * Whether a query path continues into a class: only into one the compiler can tell is a plain bean, when in doubt a
 * leaf. A plain bean is
 *
 * - a class or a plain interface, not an abstract, sealed or value class, an enumeration, an object or an annotation,
 *   of the application (not `kotlin.`, `java.`, `javax.`) and not one of [WOW_WRITTEN];
 * - with no supertype Jackson writes otherwise than as a bean ([LEAF_SUPERTYPES]: a container, a map, text, a number,
 *   a date, a Jackson tree, a class that serializes itself, ...), decided by the type relation and not by a package
 *   (#7940, a map's subclass of #7871);
 * - with no annotation the compiler does not read, on it, a supertype or a member, bundles
 *   (`@JacksonAnnotationsInside`) included, as [JacksonAnnotationKinds] classes each: a `@JsonValue`, a bundled
 *   `@JsonTypeInfo`, a `@JsonAutoDetect`, any Jackson annotation it holds no row of (#7871);
 * - and not a query leaf the module names ([QueryLeaves]).
 *
 * A member keeps its own constant when its annotations change how its value is written ([AnnotationKind.VALUE]), and
 * none when they hide or rename it as the compiler cannot tell ([AnnotationKind.SKIP]: `@JsonUnwrapped`, a name on
 * the setter or on another creator's parameter, `@get:JvmName`).
 */
internal object QueryBeans {
    /**
     * The supertypes, one of which makes a class a leaf: what Jackson writes before it looks for a bean (a container, a
     * map and its entry, a reference, text, a number, a date, a time zone, a stream, a path, an address, a byte buffer,
     * a charset, a class loader), a throwable, and Jackson's own: a tree and a class that serializes itself, Jackson
     * 3's and Jackson 2's (whose tree the Manifest's generator refuses).
     */
    val LEAF_SUPERTYPES = setOf(
        "kotlin.collections.Collection", "java.util.Collection",
        "kotlin.collections.Map", "java.util.Map",
        "kotlin.collections.Map.Entry", "java.util.Map.Entry",
        "kotlin.CharSequence", "java.lang.CharSequence",
        "kotlin.Number", "java.lang.Number",
        "kotlin.Throwable", "java.lang.Throwable",
        "java.util.Date", "java.util.Calendar", "java.util.TimeZone",
        "java.util.stream.BaseStream", "java.nio.ByteBuffer", "java.nio.file.Path", "java.nio.charset.Charset",
        "java.net.InetAddress", "java.net.InetSocketAddress", "java.lang.ClassLoader",
        "java.util.Optional", "java.util.concurrent.atomic.AtomicReference",
        "tools.jackson.databind.JsonNode", "tools.jackson.core.TreeNode", "tools.jackson.databind.JacksonSerializable",
        "com.fasterxml.jackson.databind.JsonNode", "com.fasterxml.jackson.core.TreeNode",
        "com.fasterxml.jackson.databind.JsonSerializable",
    )

    /** Wow's own classes its JSON writes by a serializer of its own (a mix-in's or a module's), not as beans. */
    val WOW_WRITTEN = setOf(
        "me.ahoo.wow.api.aggregate.AggregateRef",
        "me.ahoo.wow.spi.log.Transport",
        "me.ahoo.wow.spi.state.PublishedState",
        "me.ahoo.wow.spi.state.StateEventPayload",
    )

    private val PLATFORM_PACKAGES = listOf("kotlin.", "java.", "javax.")

    /**
     * Whether a path continues into [type], named [qualified]: a plain bean. The files its answer is read from, the
     * class's, its supertypes' and its bundles', are added to [origins].
     */
    fun isBean(
        type: KSClassDeclaration,
        qualified: String,
        leaves: QueryLeaves,
        origins: MutableSet<KSFile>,
    ): Boolean {
        if (PLATFORM_PACKAGES.any { qualified.startsWith(it) } || qualified in WOW_WRITTEN) return false
        val hierarchy = type.selfAndSupertypes().toList()
        hierarchy.mapNotNull { it.containingFile }.forEach(origins::add)
        return plainKind(type) && !leaves.named(type) && !type.jsonListsAlternatives() &&
            hierarchy.none { it.qualifiedName?.asString() in LEAF_SUPERTYPES } && annotationsRead(hierarchy, origins)
    }

    /**
     * Whether Jackson writes an application's collection [type] as the array of its elements, as the compiler reads
     * it: not a query leaf the module names, and no annotation on it, a supertype or a member that the compiler does
     * not read (a `@JsonFormat` writing it as an object, a `@JsonSerialize`, ...). The files it is read from are
     * added to [origins].
     */
    fun isArray(
        type: KSClassDeclaration,
        qualified: String,
        leaves: QueryLeaves,
        origins: MutableSet<KSFile>,
    ): Boolean {
        if (PLATFORM_PACKAGES.any { qualified.startsWith(it) }) return true
        val hierarchy = type.selfAndSupertypes().toList()
        hierarchy.mapNotNull { it.containingFile }.forEach(origins::add)
        return !leaves.named(type) && annotationsRead(hierarchy, origins)
    }

    /**
     * Whether every annotation on the classes of [hierarchy] is one the compiler reads or one that changes nothing,
     * and none on a member they declare makes them no plain bean.
     */
    private fun annotationsRead(hierarchy: List<KSClassDeclaration>, origins: MutableSet<KSFile>): Boolean =
        hierarchy.all { declaration -> declaration.annotations.all { readOnClass(it, origins) } } &&
            hierarchy.none { declaration -> marksLeaf(declaration, origins) }

    /**
     * What [sites] (each with where it stands) make of a member written: [AnnotationKind.SKIP] when one hides or
     * renames it, else [AnnotationKind.VALUE] when one changes how its value is written, else [AnnotationKind.READ].
     */
    fun memberKind(sites: List<Pair<KSAnnotated, AnnotationPlace>>, origins: MutableSet<KSFile>): AnnotationKind {
        val kinds = sites.flatMap { (site, place) ->
            site.annotations.flatMap { kinds(it, place, false, emptySet(), origins) }
        }
        return when {
            AnnotationKind.SKIP in kinds -> AnnotationKind.SKIP
            AnnotationKind.VALUE in kinds -> AnnotationKind.VALUE
            else -> AnnotationKind.READ
        }
    }

    /**
     * Whether this Java [field] is `transient`, read as Kotlin's `@Transient` is ([JacksonAnnotationKinds]): the state's
     * schema leaves its property out, getter and all, so no constant names it.
     */
    fun transientField(field: KSPropertyDeclaration): Boolean = Modifier.JAVA_TRANSIENT in field.modifiers

    /**
     * Whether Jackson writes no property of the declared type [type]: its class, or a supertype, is marked
     * `@JsonIgnoreType` (not `false`), as Jackson leaves out a property of an ignored type, not an element of one.
     */
    fun ignoredType(type: KSType): Boolean {
        val declaration = type.declaration.classOf() ?: return false
        return declaration.selfAndSupertypes().any { candidate ->
            val mark = candidate.annotations.firstOrNull { it.isOf(JsonIgnoreType::class.java.name) }
            mark != null && mark.argument(VALUE) != false
        }
    }

    /** Whether no path continues into a class of this kind: one that is no class or plain interface of its own. */
    private fun plainKind(type: KSClassDeclaration): Boolean = when (type.classKind) {
        ClassKind.CLASS -> type.modifiers.none {
            it == Modifier.ABSTRACT || it == Modifier.SEALED || it == Modifier.VALUE || it == Modifier.INLINE
        }
        // A sealed interface is its subtypes' alternatives, each with properties of its own.
        ClassKind.INTERFACE -> Modifier.SEALED !in type.modifiers
        else -> false
    }

    /** Whether a class's [annotation], or what it bundles, is one the compiler reads or one that changes nothing. */
    private fun readOnClass(annotation: KSAnnotation, origins: MutableSet<KSFile>): Boolean =
        kinds(annotation, AnnotationPlace.CLASS, false, emptySet(), origins)
            .all { it == AnnotationKind.READ || it == AnnotationKind.NEUTRAL }

    /**
     * Whether a member [declaration] declares, a property's accessors and a function's parameters included, carries an
     * annotation that makes its owner no plain bean ([AnnotationKind.LEAF]: a `@JsonValue`, ...).
     */
    private fun marksLeaf(declaration: KSClassDeclaration, origins: MutableSet<KSFile>): Boolean =
        declaration.declarations.flatMap { member ->
            when (member) {
                is KSPropertyDeclaration -> listOfNotNull(member, member.getter, member.setter).asSequence()
                    .map { it to AnnotationPlace.NAMED }
                is KSFunctionDeclaration -> sequenceOf(member to AnnotationPlace.FUNCTION) +
                    member.parameters.asSequence().map { it to AnnotationPlace.PARAMETER }
                else -> emptySequence()
            }
        }.any { (site, place) ->
            site.annotations.any { annotation ->
                AnnotationKind.LEAF in kinds(annotation, place, false, emptySet(), origins)
            }
        }

    /**
     * The kinds of [annotation] at [place]: its row's ([JacksonAnnotationKinds]), as the compiler reads it there, or
     * the kinds of what it bundles (`@JacksonAnnotationsInside`, at any depth, [seen] the bundles on the way), [bundled]
     * when it is in one; none for an annotation Jackson does not read.
     */
    private fun kinds(
        annotation: KSAnnotation,
        place: AnnotationPlace,
        bundled: Boolean,
        seen: Set<KSDeclaration>,
        origins: MutableSet<KSFile>,
    ): List<AnnotationKind> {
        val type = annotation.annotationClass()
        val name = type.qualifiedName?.asString() ?: return emptyList()
        val row = JacksonAnnotationKinds.kindsOf(name)
        if (row == null) {
            if (type in seen || type.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) {
                return emptyList()
            }
            type.containingFile?.let { origins.add(it) }
            return type.annotations.flatMap { kinds(it, place, true, seen + type, origins) }.toList()
        }
        val kind = if (place == AnnotationPlace.CLASS) {
            onClass(name, row, annotation, bundled)
        } else {
            onMember(name, row, annotation, place, bundled)
        }
        return listOf(kind)
    }

    /** The kind of a class's annotation [name] of [row]: what the compiler reads, as it reads it, else a leaf. */
    private fun onClass(
        name: String,
        row: JacksonAnnotationKinds.Kinds,
        annotation: KSAnnotation,
        bundled: Boolean,
    ): AnnotationKind = when {
        row.onClass != AnnotationKind.READ && row.onClass != AnnotationKind.NEUTRAL -> AnnotationKind.LEAF
        // The compiler reads these on the declaration alone, where the Manifest's generator reads them too.
        bundled && name in DIRECT -> AnnotationKind.LEAF
        // A type id beside the properties keeps them; a wrapper writes them one level down.
        name == JSON_TYPE_INFO && annotation.enumArgument(INCLUDE) !in BESIDE -> AnnotationKind.LEAF
        else -> row.onClass
    }

    /** The kind of a member's annotation [name] of [row] at [place], as the compiler reads it there. */
    private fun onMember(
        name: String,
        row: JacksonAnnotationKinds.Kinds,
        annotation: KSAnnotation,
        place: AnnotationPlace,
        bundled: Boolean,
    ): AnnotationKind = when (name) {
        JSON_PROPERTY -> onJsonProperty(annotation, place, bundled)
        JSON_SETTER -> if (named(annotation)) AnnotationKind.SKIP else row.onMember
        // Bundled on a creator's parameter (it cannot stand there itself), it drops the property, which no reader sees.
        JSON_IGNORE -> if (place == AnnotationPlace.PARAMETER && annotation.argument(VALUE) != false) {
            AnnotationKind.SKIP
        } else {
            row.onMember
        }
        JSON_UNWRAPPED -> if (annotation.argument(ENABLED) == false) AnnotationKind.NEUTRAL else row.onMember
        BEANS_TRANSIENT -> if (annotation.argument(VALUE) == false) AnnotationKind.NEUTRAL else row.onMember
        // A synthetic setter hides the setter alone; the getter still writes the property.
        JVM_SYNTHETIC -> if (place == AnnotationPlace.SETTER) AnnotationKind.NEUTRAL else row.onMember
        else -> row.onMember
    }

    /**
     * The kind of a member's `@JsonProperty` [annotation] at [place]: a name and an access the compiler reads at the
     * property, its getter, its field and its primary constructor parameter (`wireNameAt`, `jsonWriteOnlyIn`). On a
     * setter or another creator's parameter, a name or `WRITE_ONLY` leaves the property no constant: Jackson may take
     * either, where an accessor before it in its order says nothing.
     */
    private fun onJsonProperty(annotation: KSAnnotation, place: AnnotationPlace, bundled: Boolean): AnnotationKind =
        when {
            named(annotation) && (bundled || place in UNREAD_NAME_PLACES) -> AnnotationKind.SKIP
            place in UNREAD_NAME_PLACES && annotation.enumArgument(ACCESS) == WRITE_ONLY -> AnnotationKind.SKIP
            else -> AnnotationKind.READ
        }

    /** Whether this `@JsonProperty` or `@JsonSetter` names its member: a value not empty, or one KSP did not read. */
    private fun named(annotation: KSAnnotation): Boolean = when (val value = annotation.argument(VALUE)) {
        is String -> value.isNotEmpty()
        // Not given: the default, empty. Given with no value KSP could read: a name the compiler cannot tell.
        else -> annotation.arguments.any { it.name?.asString() == VALUE }
    }

    /** The value KSP lists for the argument [name], given or by default; null when it lists none. */
    private fun KSAnnotation.argument(name: String): Any? =
        (arguments + defaultArguments).firstOrNull { it.name?.asString() == name }?.value

    /**
     * The name of the enum entry the argument [name] holds, given or by default, as KSP 2 lists it (the entry's
     * declaration); null when it lists none, which a caller takes for an entry it does not know.
     */
    private fun KSAnnotation.enumArgument(name: String): String? =
        (argument(name) as? KSDeclaration)?.simpleName?.asString()

    private const val VALUE = "value"
    private const val ENABLED = "enabled"
    private const val INCLUDE = "include"
    private const val ACCESS = "access"
    private val WRITE_ONLY = JsonProperty.Access.WRITE_ONLY.name
    private val JSON_PROPERTY = JsonProperty::class.java.name
    private val JSON_IGNORE = JsonIgnore::class.java.name
    private val JSON_SETTER = JsonSetter::class.java.name
    private val JSON_UNWRAPPED = JsonUnwrapped::class.java.name
    private val JSON_TYPE_INFO = JsonTypeInfo::class.java.name
    private const val BEANS_TRANSIENT = "java.beans.Transient"
    private val JVM_SYNTHETIC = JvmSynthetic::class.java.name

    /** Where a type id stands beside the properties, the class's own place for `EXTERNAL_PROPERTY`. */
    private val BESIDE = setOf(
        JsonTypeInfo.As.PROPERTY.name,
        JsonTypeInfo.As.EXISTING_PROPERTY.name,
        JsonTypeInfo.As.EXTERNAL_PROPERTY.name,
    )

    /** Where a name on a `@JsonProperty` is one the compiler does not read: Jackson takes it, the compiler does not. */
    private val UNREAD_NAME_PLACES = setOf(AnnotationPlace.SETTER, AnnotationPlace.PARAMETER)

    /** The class annotations the compiler reads only where they are written, never in a bundle. */
    private val DIRECT = setOf(
        JsonTypeInfo::class.java.name,
        JsonSubTypes::class.java.name,
        JsonNaming::class.java.name,
        JsonIgnoreProperties::class.java.name,
        JsonIgnoreType::class.java.name,
    )
}
