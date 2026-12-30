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

package me.ahoo.wow.compiler.model.source

import com.google.devtools.ksp.isPublic
import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFile
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSTypeAlias
import com.google.devtools.ksp.symbol.KSTypeParameter
import com.google.devtools.ksp.symbol.Nullability
import com.google.devtools.ksp.symbol.Variance
import me.ahoo.wow.compiler.model.KotlinNames
import me.ahoo.wow.compiler.model.symbol.AnnotationKind
import me.ahoo.wow.compiler.model.symbol.AnnotationPlace
import me.ahoo.wow.compiler.model.symbol.JacksonAnnotationKinds
import me.ahoo.wow.compiler.model.symbol.JavaBeans
import me.ahoo.wow.compiler.model.symbol.QueryBeans
import me.ahoo.wow.compiler.model.symbol.QueryLeaves
import me.ahoo.wow.compiler.model.symbol.aliased
import me.ahoo.wow.compiler.model.symbol.allSuperTypesExpanded
import me.ahoo.wow.compiler.model.symbol.annotationSites
import me.ahoo.wow.compiler.model.symbol.beanSetter
import me.ahoo.wow.compiler.model.symbol.declarations
import me.ahoo.wow.compiler.model.symbol.hierarchyFiles
import me.ahoo.wow.compiler.model.symbol.hierarchyProperties
import me.ahoo.wow.compiler.model.symbol.isModuleInternal
import me.ahoo.wow.compiler.model.symbol.iteratedElement
import me.ahoo.wow.compiler.model.symbol.jsonAnyGetterAt
import me.ahoo.wow.compiler.model.symbol.jsonAnyGetterByField
import me.ahoo.wow.compiler.model.symbol.jsonAnyGetterByGetter
import me.ahoo.wow.compiler.model.symbol.jsonAnyGetterNames
import me.ahoo.wow.compiler.model.symbol.jsonIgnored
import me.ahoo.wow.compiler.model.symbol.jsonIgnoredAt
import me.ahoo.wow.compiler.model.symbol.jsonIgnoredProperties
import me.ahoo.wow.compiler.model.symbol.jsonNamedExplicitlyAt
import me.ahoo.wow.compiler.model.symbol.jsonNaming
import me.ahoo.wow.compiler.model.symbol.jsonWriteOnlyIn
import me.ahoo.wow.compiler.model.symbol.overriddenChain
import me.ahoo.wow.compiler.model.symbol.parameterSites
import me.ahoo.wow.compiler.model.symbol.render
import me.ahoo.wow.compiler.model.symbol.sourceName
import me.ahoo.wow.compiler.model.symbol.wireNameAt
import me.ahoo.wow.compiler.model.symbol.wireNameIn
import me.ahoo.wow.manifest.QueryFieldNames
import tools.jackson.databind.PropertyNamingStrategies

/**
 * The query fields of an aggregate's state: `<State>Properties`, an object extending
 * `wow-query-api`'s `SnapshotProperties` (the snapshot's system fields) with a `QueryField` per path of the state
 * a snapshot query can name, `state.<path>`. Generated only when the module has `wow-query-api` on its class path.
 *
 * A path follows what Jackson writes and the state schema of the Manifest describes: each public property, with a
 * backing field or computed (a getter alone, `val total: Int get() = ...`, which Jackson writes into the snapshot
 * too), under its `@JsonProperty` name or its name as the class's `@JsonNaming` translates it, without the `@JsonIgnore`d ones and those a class's `@JsonIgnoreProperties`
 * names, and without the one whose place an any-getter's entries take, whose key Jackson does not write: a property
 * whose getter is the any-getter, one of its field's own name whose field is, and one of the name of an any-getter
 * function, a mark merged from a member it overrides or bundled in an annotation counting as Jackson counts it.
 * It descends into a property of a class the compiler can tell Jackson writes as a plain bean, and into the element
 * class of whatever Jackson writes as an array, decided by the type's hierarchy: a collection in any shape (a list, a
 * set, a `SortedSet`, a `Deque`, a class extending `ArrayList<Line>` that no annotation writes otherwise), an object
 * array, and a property declared as an `Iterable` (an element's fields are named inside its `ELEMENT_MATCH`, which the
 * DSL reads relative to the element). A `Sequence` of a class is a problem naming the property: Jackson reads its
 * elements back as maps. Every other class is a leaf ([QueryBeans]): the compiler reads
 * symbols, not Jackson's serializers, so a path continues only where it is sure of the names Jackson writes, and fewer
 * constants is a loss a query makes up with the path's text, where a constant naming a path Jackson does not write
 * stops the build (`StateQueryFields`). A plain bean is a class or a plain interface of the application, not an enum,
 * an object, a value, abstract or sealed class or a sealed interface, nor a class that lists two or more subtypes
 * (`@JsonSubTypes`, which the Manifest's generator describes as their alternatives, #7869); none of its supertypes is
 * one Jackson writes otherwise (a container, a map, text, a number, a date, a Jackson tree, #7940, a class that writes
 * itself), decided by the type relation and not by a package; no annotation on it, a supertype or a member is one the
 * compiler does not read (a `@JsonValue`, a `@JsonFormat` on the class, any Jackson annotation it has no row of,
 * bundled or not, #7871: [JacksonAnnotationKinds]); and the module names it no query leaf (`wow { queryLeaves }`, and
 * the classes of `wow { schemaOverrides }`). The state itself is one, or it has no constant of its own. A class already
 * on the path is a leaf too. A property whose annotations change how its value is written (a `@JsonFormat`, a
 * `@JsonSerialize`, ... on it), or that the module names a query leaf (`<class>#<property>`), keeps its own constant
 * and ends its path; one they hide or rename as the compiler cannot tell (`@JsonUnwrapped`, a name on its setter, a
 * Java bean's setter included, or on the parameter of another creator Jackson links to it, the primary constructor's
 * of a subclass among them, `@get:JvmName`), one of a type marked `@JsonIgnoreType`, and one Jackson reads and does
 * not write (`@JsonProperty(access = WRITE_ONLY)`, #7828), has none.
 * Each constant is named after its path, as
 * `wow-manifest`'s [QueryFieldNames] names it, the same function the api module's generated `<Context>Contract` names
 * the state schema's paths with: the JSON property names in upper snake case, a nested one after
 * `__`: `STATE__ITEMS__PRODUCT_ID`. The object is `internal` when its state is (or a class it is nested in): its
 * constants are typed by the state's fields, which may be of the module's `internal` types.
 */
internal object QueryPropertiesSource {
    const val SNAPSHOT_PROPERTIES = "me.ahoo.wow.api.query.SnapshotProperties"
    private const val QUERY_FIELD = "me.ahoo.wow.api.query.QueryField"
    private const val ANY = "kotlin.Any?"
    private const val STATE = QueryFieldNames.STATE
    private const val ARRAY = "kotlin.Array"
    private const val SEQUENCE = "kotlin.sequences.Sequence"

    /** A class that is one of these, or has one among its supertypes, is a collection Jackson writes as an array. */
    private val COLLECTIONS = setOf("kotlin.collections.Collection", "java.util.Collection")

    /**
     * The interfaces of a value Jackson writes as an array only when a property is declared as one: the list or the
     * sequence it holds. A class of the application implementing one is a bean, with properties of its own.
     */
    private val ITERATED = setOf(
        "kotlin.collections.Iterable",
        "kotlin.collections.MutableIterable",
        "java.lang.Iterable",
        SEQUENCE,
    )

    /** One generated constant: its [name], the logical [path] it holds and the Kotlin [type] of its values. */
    data class Property(val name: String, val path: String, val type: String = ANY)

    /** A property Jackson writes under [wireName], of [type]; [leaf] when its path ends at it. */
    private data class Member(val wireName: String, val type: KSType, val leaf: Boolean)

    /** Whether the module has `wow-query-api` on its class path. */
    fun available(resolver: Resolver): Boolean =
        resolver.getClassDeclarationByName(resolver.getKSNameFromString(SNAPSHOT_PROPERTIES)) != null

    /**
     * Writes [state]'s `<State>Properties`, unless [generated], the states already written, holds it, with no path
     * continuing into a class or below a property of the module's query [leaves]. The problems of its paths' Jackson
     * annotations, an argument without a value, are what it returns instead, writing nothing.
     *
     * An isolating output, whose origins are every file its paths are read from: the [root]'s, the state's, those of
     * each property's class, whether a path walks into it, ends at it or leaves it out, their supertypes', their
     * annotations' and those of every type alias any of these is written through. So KSP writes it again whenever one
     * of them changes, not only when the state's own file does.
     */
    fun generate(
        codeGenerator: CodeGenerator,
        state: KSClassDeclaration,
        root: KSClassDeclaration,
        generated: MutableSet<String>,
        leaves: QueryLeaves,
        languageVersion: KotlinVersion = KotlinVersion.CURRENT,
    ): List<String> {
        if (!generated.add(state.qualifiedName!!.asString())) {
            return emptyList()
        }
        val problems = mutableListOf<String>()
        val origins = linkedSetOf<KSFile>()
        listOfNotNull(root.containingFile).forEach(origins::add)
        val properties = properties(state, leaves, problems, origins, languageVersion)
        if (problems.isNotEmpty()) {
            return problems.distinct()
        }
        codeGenerator.createNewFile(
            Dependencies(aggregating = false, sources = origins.toTypedArray()),
            state.packageName.asString(),
            className(state),
        ).bufferedWriter().use { it.write(render(state, properties)) }
        return emptyList()
    }

    /** The name of the object generated for [state]: its simple names joined, then `Properties`. */
    fun className(state: KSClassDeclaration): String =
        state.qualifiedName!!.asString().removePrefix("${state.packageName.asString()}.").replace(".", "") +
            "Properties"

    /**
     * The paths of [state] a query names, in declaration order, each once, none into or below one of [leaves]; their
     * annotations' in [problems], and the files of the classes they are read from in [origins]. None when the state
     * is no plain bean ([QueryBeans.isBean]).
     */
    fun properties(
        state: KSClassDeclaration,
        leaves: QueryLeaves,
        problems: MutableList<String>,
        origins: MutableSet<KSFile>,
        languageVersion: KotlinVersion,
    ): List<Property> {
        val properties = linkedMapOf<String, Property>()
        val qualified = state.qualifiedName!!.asString()
        if (QueryBeans.isBean(state, qualified, leaves, origins)) {
            collect(state, STATE, listOf(qualified), leaves, properties, problems, origins, languageVersion)
        }
        return properties.values.toList()
    }

    fun render(state: KSClassDeclaration, properties: List<Property>): String = buildString {
        val packageName = state.packageName.asString()
        appendLine("// Generated by wow-compiler (ModelSymbolProcessor); do not edit.")
        if (packageName.isNotEmpty()) {
            appendLine("package ${KotlinNames.qualified(packageName)}")
        }
        appendLine()
        appendLine("/**")
        appendLine(" * The query fields of [${state.qualifiedName!!.asString()}] snapshots: the system fields of")
        appendLine(" * [$SNAPSHOT_PROPERTIES] and the state's own, `state.*`.")
        appendLine(" */")
        // As visible as its state: an internal state's fields may be of the module's internal types.
        val visibility = if (state.isModuleInternal()) "internal" else "public"
        appendLine(GeneratedMarks.CLASS)
        appendLine("$visibility object ${KotlinNames.quoted(className(state))} : $SNAPSHOT_PROPERTIES() {")
        properties.forEach {
            appendLine(
                "    public val ${it.name}: $QUERY_FIELD<${it.type}> = " +
                    "$QUERY_FIELD.of(\"${KotlinNames.escapedString(it.path)}\")",
            )
        }
        appendLine("}")
    }

    private fun collect(
        owner: KSClassDeclaration,
        path: String,
        visited: List<String>,
        leaves: QueryLeaves,
        properties: MutableMap<String, Property>,
        problems: MutableList<String>,
        origins: MutableSet<KSFile>,
        languageVersion: KotlinVersion,
    ) {
        // Its own properties and its supertypes', each of a file of its own.
        origins += owner.hierarchyFiles()
        val written = Written(
            owner,
            owner.jsonIgnoredProperties(problems),
            owner.jsonNaming(problems),
            leaves,
            languageVersion,
        )
        val members = fieldsOf(written, problems, origins) + gettersOf(written, problems, origins)
        // An any-getter function takes the place of the property of its name, whose key Jackson does not write.
        val anyGetters = owner.jsonAnyGetterNames(problems)
        members.forEach { (wireName, type, leaf) ->
            if (!QueryFieldNames.isSegment(wireName) || wireName in anyGetters) return@forEach
            val childPath = "$path.$wireName"
            val childName = QueryFieldNames.constantOf(childPath)
            if (properties.putIfAbsent(childName, Property(childName, childPath, type.kotlinType())) != null) {
                return@forEach
            }
            if (leaf) return@forEach
            val nested = type.nestedClass(owner, wireName, leaves, problems, origins) ?: return@forEach
            val qualified = nested.qualifiedName!!.asString()
            if (qualified !in visited) {
                collect(nested, childPath, visited + qualified, leaves, properties, problems, origins, languageVersion)
            }
        }
    }

    /**
     * What a class's members are read against: its [owner], the names its `@JsonIgnoreProperties` lists ([ignored]),
     * its [naming] strategy, the module's query [leaves], the compilation's Kotlin [languageVersion], and the
     * parameters Jackson may link to its properties as a creator's ([parameters]).
     */
    private class Written(
        val owner: KSClassDeclaration,
        val ignored: Set<String>,
        val naming: PropertyNamingStrategies.NamingBase?,
        val leaves: QueryLeaves,
        val languageVersion: KotlinVersion,
    ) {
        val parameters = owner.parameterSites()

        /**
         * Where an annotation of the property [name] stands beyond its declarations: the bean setter of its name
         * ([setter], a Java bean's `setCity` and the setters it overrides, with their parameters), and the parameters
         * of another creator of that name, each as the compiler reads it there.
         */
        fun sitesOf(name: String, setter: List<KSFunctionDeclaration>): List<Pair<KSAnnotated, AnnotationPlace>> =
            setter.flatMap { function ->
                (listOf(function) + function.parameters).map { it to AnnotationPlace.SETTER }
            } + parameters[name].orEmpty().map { it to AnnotationPlace.PARAMETER }
    }

    /**
     * The properties of [written]'s owner Jackson writes, each under its name, with its type. A Java bean's private
     * field is written through its public getter, whose annotations count too (#6839), a base class's as the class's
     * own (#6974), and its setter's (`setCity`). One whose annotations hide or rename it as the compiler cannot tell,
     * one of an ignored type, one whose bean setter is ignored where no accessor names it explicitly, and one Jackson
     * reads and does not write (`@JsonProperty(access = WRITE_ONLY)`, #7828, whose path the state's schema holds all
     * the same), is none ([member]).
     */
    private fun fieldsOf(written: Written, problems: MutableList<String>, origins: MutableSet<KSFile>): List<Member> {
        val owner = written.owner
        return owner.hierarchyProperties()
            .distinctBy { it.simpleName.asString() }
            .mapNotNull { property ->
                val name = property.simpleName.asString()
                val getter = JavaBeans.getterOf(property, owner)
                val getterChain = getter?.overriddenChain().orEmpty()
                val wireName = if (getter == null) {
                    property.wireNameIn(owner, problems, written.naming, written.languageVersion)
                } else {
                    wireNameAt(name, getterChain + property, problems, written.naming)
                }
                val getterIgnored = getter != null && jsonIgnoredAt(getterChain, problems)
                val setter = owner.beanSetter(name)?.overriddenChain().orEmpty()
                val writeOnly = getter?.jsonWriteOnlyIn(owner, problems) ?: property.jsonWriteOnlyIn(owner, problems)
                // The any-getter's entries are written in its property's place, and no key of it (#7761): a getter's
                // under any name, a field's under its own alone.
                val anyGetter = property.jsonAnyGetterByGetter(problems) ||
                    getter != null && jsonAnyGetterAt(getterChain, problems) ||
                    property.jsonAnyGetterByField(problems) && wireName == name
                val sites = property.annotationSites(owner, written.languageVersion) +
                    getterChain.map { it to AnnotationPlace.NAMED } +
                    written.sitesOf(name, setter)
                // A bean setter Jackson ignores drops the property, unless an accessor it reads names it explicitly.
                val setterIgnored = jsonIgnoredAt(setter, problems) &&
                    !jsonNamedExplicitlyAt(sites.filter { it.second == AnnotationPlace.NAMED }.map { it.first })
                val declaring = property.declarations().mapNotNull { it.parentDeclaration }.toList() + owner
                val named = written.leaves.named(declaring, name)
                member(wireName, property.type.resolve(), sites, named, origins)
                    ?.takeIf {
                        property.isQueryable(getter != null, wireName, written.ignored, problems) && !getterIgnored &&
                            !setterIgnored && writeOnly == null && !anyGetter && !QueryBeans.transientField(property)
                    }
            }.toList()
    }

    /**
     * The getters of a Java bean, [written]'s owner, that read no field of their name, which Jackson writes all the
     * same, read as [fieldsOf] reads a property.
     */
    private fun gettersOf(written: Written, problems: MutableList<String>, origins: MutableSet<KSFile>): List<Member> {
        val owner = written.owner
        val fields = owner.hierarchyProperties().mapTo(HashSet()) { it.simpleName.asString() }
        return JavaBeans.computed(owner, fields).mapNotNull { (name, getter) ->
            val chain = getter.overriddenChain()
            val wireName = wireNameAt(name, chain, problems, written.naming)
            val setter = owner.beanSetter(name)?.overriddenChain().orEmpty()
            val declaring = chain.mapNotNull { it.parentDeclaration } + owner
            member(
                wireName,
                getter.returnType!!.resolve(),
                chain.map { it to AnnotationPlace.NAMED } + written.sitesOf(name, setter),
                written.leaves.named(declaring, name),
                origins,
            )
                ?.takeIf {
                    name !in written.ignored && wireName !in written.ignored &&
                        !jsonIgnoredAt(chain, problems) &&
                        !(jsonIgnoredAt(setter, problems) && !jsonNamedExplicitlyAt(chain)) &&
                        getter.jsonWriteOnlyIn(owner, problems) == null && !jsonAnyGetterAt(chain, problems)
                }
        }
    }

    /**
     * The member Jackson writes under [wireName], of [type], as the annotations at its [sites] make it: none when they
     * hide or rename it as the compiler cannot tell, or its type is marked `@JsonIgnoreType`; a leaf when they change
     * how its value is written, or the module [named] it a query leaf. The files of its annotations and of its type are
     * added to [origins], a member left out too: it comes back when one of them changes.
     */
    private fun member(
        wireName: String,
        type: KSType,
        sites: List<Pair<KSAnnotated, AnnotationPlace>>,
        named: Boolean,
        origins: MutableSet<KSFile>,
    ): Member? {
        val kind = QueryBeans.memberKind(sites, origins)
        val ignored = QueryBeans.ignoredType(type, origins)
        if (kind == AnnotationKind.SKIP || ignored) return null
        return Member(wireName, type, named || kind == AnnotationKind.VALUE)
    }

    /**
     * This type as Kotlin code, the values a constant of it holds: its qualified name, its type arguments and its
     * nullability; a platform type of a Java state is nullable, and a type parameter is [ANY].
     */
    private fun KSType.kotlinType(): String {
        val name = declaration.sourceName()
            ?.takeUnless { declaration is KSTypeParameter }
            ?: return ANY
        val arguments = when {
            arguments.isNotEmpty() -> arguments.joinToString(", ", "<", ">") { argument ->
                val type = argument.type?.resolve() ?: return@joinToString "*"
                when (argument.variance) {
                    Variance.STAR -> "*"
                    Variance.COVARIANT -> "out ${type.kotlinType()}"
                    Variance.CONTRAVARIANT -> "in ${type.kotlinType()}"
                    Variance.INVARIANT -> type.kotlinType()
                }
            }

            // A raw Java generic type carries no type arguments, where Kotlin requires star projections (`<*>`).
            declaration.typeParameters.isNotEmpty() ->
                declaration.typeParameters.joinToString(", ", "<", ">") { "*" }

            else -> ""
        }
        return name + arguments + if (nullability == Nullability.NOT_NULL) "" else "?"
    }

    /** Whether Jackson writes this property: public, or a Java field a public getter reads ([read]), and not ignored. */
    private fun KSPropertyDeclaration.isQueryable(
        read: Boolean,
        wireName: String,
        ignored: Set<String>,
        problems: MutableList<String>,
    ): Boolean = (isPublic() || read) && extensionReceiver == null &&
        simpleName.asString() !in ignored && wireName !in ignored &&
        !jsonIgnored(problems)

    /**
     * The class whose properties a path continues into past [owner]'s property [wireName] of this type: the type
     * itself, or the element type of a collection, an array or a declared iterable. A sequence's element class, which
     * Jackson reads back as maps, is a problem to [problems] instead.
     */
    private fun KSType.nestedClass(
        owner: KSClassDeclaration,
        wireName: String,
        leaves: QueryLeaves,
        problems: MutableList<String>,
        origins: MutableSet<KSFile>,
    ): KSClassDeclaration? {
        (declaration as? KSTypeAlias)?.let {
            return aliased(it).nestedClass(owner, wireName, leaves, problems, origins)
        }
        val type = declaration as? KSClassDeclaration ?: return null
        // A public property's type is never local: Kotlin approximates a local type to a supertype that has a name. A
        // type that does not resolve, written through an alias, has none, and names no nested class.
        val qualified = type.qualifiedName?.asString() ?: return null
        val element = elementOf(type, qualified)
            ?: return type.takeIf { QueryBeans.isBean(it, qualified, leaves, origins) }
        // An application's collection an annotation writes otherwise, or one the module names, is a leaf.
        if (!QueryBeans.isArray(type, qualified, leaves, origins)) return null
        val nested = element.nestedClass(owner, wireName, leaves, problems, origins)
        if (nested != null && qualified == SEQUENCE) {
            problems += "${owner.qualifiedName!!.asString()}.$wireName is a Sequence of " +
                "${nested.qualifiedName!!.asString()}: Jackson writes a Sequence as an array but reads its elements " +
                "back as maps, so a state holds none of these, and its query fields could name none of their " +
                "fields; hold them in a List or a Set"
            return null
        }
        return nested
    }

    /**
     * The element type of this type of the class [type], named [qualified], when Jackson writes it as an array: an
     * object array, a collection (a class whose supertypes reach `Collection`: a `SortedSet`, an `ArrayDeque`, a class
     * extending `ArrayList<Line>`), or an [ITERATED] interface; null for any other type. The element type is the one
     * its `iterator()` yields as a member of this type, a supertype's type argument substituted.
     */
    private fun KSType.elementOf(type: KSClassDeclaration, qualified: String): KSType? {
        // Each has one type parameter, a star projection or Java raw type of which has no type.
        if (qualified == ARRAY || qualified in ITERATED) {
            return arguments.singleOrNull()?.type?.resolve()
        }
        val collection = qualified in COLLECTIONS ||
            type.allSuperTypesExpanded().any { it.declaration.qualifiedName?.asString() in COLLECTIONS }
        if (!collection) return null
        return iteratedElement(type)
    }
}
