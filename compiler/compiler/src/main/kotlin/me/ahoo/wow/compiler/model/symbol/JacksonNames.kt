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
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.google.devtools.ksp.getDeclaredProperties
import com.google.devtools.ksp.isConstructor
import com.google.devtools.ksp.isPublic
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import com.google.devtools.ksp.symbol.Origin
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.PropertyNamingStrategy
import tools.jackson.databind.annotation.JsonNaming

// What Jackson, and so Wow's JSON, makes of a property, as its annotations say: the name it writes it under, and whether
// it writes it at all. The query fields of a state and the property of a command that holds its aggregate's id follow it.
// A Jackson annotation with an argument without a value is one of the problems ([argumentsOf]).

/**
 * The name Jackson writes this property under: its `@JsonProperty` value, else its own name as the [naming] strategy
 * of the class being written translates it ([jsonNaming]).
 */
internal fun KSPropertyDeclaration.wireName(
    problems: MutableList<String>,
    naming: PropertyNamingStrategies.NamingBase?,
): String = wireNameAt(simpleName.asString(), jacksonHolders(), problems, naming)

/**
 * The name Jackson writes this property under when it writes the class [owner]: as [wireName] reads it, at the sites
 * Jackson reads a name at for [owner] ([namedHoldersIn]).
 */
internal fun KSPropertyDeclaration.wireNameIn(
    owner: KSClassDeclaration,
    problems: MutableList<String>,
    naming: PropertyNamingStrategies.NamingBase?,
): String = wireNameAt(simpleName.asString(), namedHoldersIn(owner), problems, naming)

/**
 * The name Jackson writes the member [name], whose annotations stand at [sites] (nearest first), under: the first
 * `@JsonProperty` value there, else [name] as the [naming] strategy translates it. A record component's sites are its
 * constructor parameter and its accessor (#6839).
 */
internal fun wireNameAt(
    name: String,
    sites: List<KSAnnotated>,
    problems: MutableList<String>,
    naming: PropertyNamingStrategies.NamingBase?,
): String = sites.mapNotNull { it.argumentsOf(JsonProperty::class, problems)?.string(AnnotationArguments.VALUE) }
    .firstOrNull(String::isNotEmpty)
    // A NamingBase translates every name alike, whatever the mapper and the member.
    ?: naming?.nameForField(null, null, name) ?: name

/**
 * The naming strategy Jackson writes this class's properties with: the `@JsonNaming` of the class, else of the nearest
 * supertype that has one, as Jackson finds it, a supertype written through a type alias being the alias's class
 * ([selfAndSupertypes]); null when none has, or when the nearest names none (`@JsonNaming`'s default,
 * `PropertyNamingStrategy` itself, which lifts a supertype's). The processor runs the strategy class itself, so a path
 * is the name Jackson writes, not a copy of its rule: one of Jackson's `PropertyNamingStrategies`. Another (an
 * application's own, which the processor cannot load) is one of [problems].
 */
internal fun KSClassDeclaration.jsonNaming(problems: MutableList<String>): PropertyNamingStrategies.NamingBase? {
    val owner = selfAndSupertypes()
        .firstOrNull { it.annotations.any { annotation -> annotation.isOf(JsonNaming::class.java.name) } }
        ?: return null
    // An argument KSP has not read is one of the problems already.
    val arguments = owner.argumentsOf(JsonNaming::class, problems) ?: return null
    val name = arguments.type(AnnotationArguments.VALUE).declaration.binaryName()
    if (name == PropertyNamingStrategy::class.java.name) return null
    val loaded = runCatching {
        Class.forName(name, true, JsonNaming::class.java.classLoader)
            .asSubclass(PropertyNamingStrategies.NamingBase::class.java)
    }.getOrNull()
    if (loaded == null) {
        problems += "@JsonNaming of ${owner.binaryName()} names $name: the model names its properties as Jackson " +
            "writes them only with one of Jackson's PropertyNamingStrategies, which it runs; name each property " +
            "with @JsonProperty instead"
        return null
    }
    return loaded.getDeclaredConstructor().newInstance()
}

/**
 * Whether Jackson writes none of this property, as its marks say (#7704). Jackson weighs each accessor apart, and a
 * mark is a `@JsonIgnore` or an annotation that bundles one (`@JacksonAnnotationsInside`, at any depth):
 *
 * - its field: the mark of the nearest declaration with a field of its own, on the property or its constructor
 *   parameter. A property declared anew over a supertype's holds a field of its own, which hides the supertype's, so
 *   the supertype's mark reaches it no more;
 * - its getter, and its setter: the nearest mark along the declarations it overrides, so one set back
 *   (`@get:JsonIgnore(false)`) wins over the one it overrides.
 *
 * An ignored accessor drops the property, unless another one not ignored names it with `@JsonProperty` and its getter
 * is not ignored: Jackson then drops the ignored accessors alone, and still writes it.
 */
internal fun KSPropertyDeclaration.jsonIgnored(problems: MutableList<String>): Boolean {
    val chain = declarations().toList()
    // The declarations whose field is this property's: up to the nearest that declares a field of its own.
    val fields = chain.indexOfFirst { it.declaresField() }.let { if (it < 0) chain else chain.take(it + 1) }
    // KSP gives a `@get:` and a `@set:` mark on the accessor; the property holds the field's, with its parameter.
    val accessors = mapOf(
        GETTER to chain.mapNotNull { it.getter },
        SETTER to chain.mapNotNull { it.setter },
        FIELD to fields.flatMap { field -> field.ownHolders().filterNot { it == field.getter } },
    )
    val ignored = accessors.filterValues { sites -> jsonIgnoredAt(sites, problems) }.keys
    if (ignored.isEmpty()) return false
    val named = accessors.filterValues { sites ->
        sites.any { it.argumentsOf(JsonProperty::class, problems) != null }
    }.keys
    return GETTER in ignored || (named - ignored).isEmpty()
}

/**
 * The declaration whose mark makes this property of [owner], a state or a class its query paths walk into, write-only
 * (#7828), itself or one it overrides;
 * null when none does. A mark is the `access` of a `@JsonProperty` ([accessMark]), and each accessor's is the nearest
 * along the declarations, as [jsonIgnored] weighs them: the getter's and the setter's along every declaration, the
 * field's along those whose field it is. The property is write-only when the first accessor that says anything but
 * `AUTO`, in Jackson's order for writing (getter, field, constructor parameter, setter), says `WRITE_ONLY`. An
 * interface's or a superclass's getter it overrides counts, as Jackson reads a method with those it overrides, and the
 * constructor parameter is the state's primary constructor's, whichever class declares the property.
 *
 * It reads the marks alone, as KSP gives them: not a secondary constructor's or a factory's parameter
 * (`@JsonCreator`), a Java class having no primary constructor, and nothing else that leaves a property unwritten (an
 * ignored getter beside a named setter, a getter Jackson does not detect). The state schema asks Jackson's own
 * descriptions of the compiled class instead (#7835), so the two can differ. A field declared anew hides a
 * supertype's, and its mark with it.
 */
internal fun KSPropertyDeclaration.jsonWriteOnlyIn(
    owner: KSClassDeclaration,
    problems: MutableList<String>,
): KSDeclaration? {
    val chain = declarations().toList()
    val getter = chain.accessMark(problems) { it.getter }
    return chain.writeOnlyIn(owner, getter, chain.accessMark(problems) { it.setter }, problems)
}

/**
 * The declaration whose mark makes this function of the state [owner] write-only (#7828); null when none does. Jackson
 * takes a function as a getter by a `@JsonProperty` of its own, or of a function it overrides, and as the getter of the
 * property its bean name names (`getPin`, or a Java class's `isOpen` returning a boolean: [jsonBeanProperty]). A function that is the
 * getter of no property is write-only when the nearest of those marks says `WRITE_ONLY`; the getter of a property is
 * weighed as [jsonWriteOnlyIn] weighs a property, its marks being the getter's, with the property's field, its
 * constructor parameter and its setter, a Java class's `setPin` among them. The property is then the one named.
 */
internal fun KSFunctionDeclaration.jsonWriteOnlyIn(
    owner: KSClassDeclaration,
    problems: MutableList<String>,
): KSDeclaration? {
    val getter = overriddenChain().accessMark(problems) { it }
    val property = jsonBeanProperty(owner) ?: return getter?.takeIf { (_, access) -> access == WRITE_ONLY }?.first
    val name = property.simpleName.asString()
    val setter = owner.beanSetter(name)
        ?.overriddenChain()?.accessMark(problems) { it }?.let { (_, access) -> property to access }
    return property.declarations().toList().writeOnlyIn(owner, getter, setter, problems)
}

/**
 * The property of the state [owner] Jackson takes this function as the getter of, by its bean name: a public function
 * without parameters named `get` and the name (`getPin`, `pin`), or, of a Java class, `is` and the name returning a
 * boolean, the name's first letter lower case unless its second is upper case (`getURL`, `URL`; `gettable`, `table`),
 * as Jackson's default names it. It is the
 * property of that name the nearest of [owner] and its supertypes declares (a type alias's class), private ones
 * included, as Jackson joins a class's fields to its getters; null when the function is no getter or none is declared.
 */
internal fun KSFunctionDeclaration.jsonBeanProperty(owner: KSClassDeclaration): KSPropertyDeclaration? {
    if (parameters.isNotEmpty() || extensionReceiver != null || !isPublic()) return null
    // Jackson's Kotlin module names a Kotlin class's `isOpen()` `isOpen`, the getter of no field.
    val java = origin == Origin.JAVA || origin == Origin.JAVA_LIB
    val name = beanName(GET) ?: beanName(IS)?.takeIf {
        java && returnType?.resolve()?.declaration?.qualifiedName?.asString() in BOOLEANS
    } ?: return null
    return owner.selfAndSupertypes()
        .flatMap { it.getDeclaredProperties() }
        .firstOrNull { it.simpleName.asString() == name }
}

/**
 * The declaration whose mark makes the property of these declarations (nearest first) write-only, its getter's mark
 * being [getter] and its setter's [setter] ([KSPropertyDeclaration.jsonWriteOnlyIn]); null when none does.
 */
private fun List<KSPropertyDeclaration>.writeOnlyIn(
    owner: KSClassDeclaration,
    getter: Pair<KSDeclaration, String>?,
    setter: Pair<KSDeclaration, String>?,
    problems: MutableList<String>,
): KSDeclaration? {
    val fields = indexOfFirst { it.declaresField() }.let { if (it < 0) this else take(it + 1) }
    val field = fields.accessMark(problems) { it }
    // Jackson writes the state by the state's own constructor, whichever class declares the property.
    val parameter = owner.constructorParameter(first().simpleName.asString())?.accessMark(problems)
    return listOfNotNull(getter, field, parameter?.let { first() to it }, setter)
        .firstOrNull { (_, access) -> access != JsonProperty.Access.AUTO.name }
        ?.takeIf { (_, access) -> access == WRITE_ONLY }?.first
}

/**
 * Whether the nearest mark at one of [sites], a member's, tells Jackson to write none of it: a `@JsonIgnore`, or one an
 * annotation bundles (`@JacksonAnnotationsInside`).
 */
internal fun jsonIgnoredAt(sites: List<KSAnnotated>, problems: MutableList<String>): Boolean =
    sites.firstNotNullOfOrNull { it.ignoreMark(problems) } == true

/**
 * Whether one of [sites], where Jackson reads a member's name, carries a mark Jackson takes or infers the name it
 * writes the member under from ([SERIALIZATION_NAMING_MARKS]), directly or in a bundle (`@JacksonAnnotationsInside`):
 * an explicit accessor, beside which Jackson drops only an ignored setter and goes on writing the property (the
 * read-only idiom of a named getter and an ignored setter).
 */
internal fun jsonNamedExplicitlyAt(sites: List<KSAnnotated>): Boolean =
    sites.any { site -> site.annotations.any { it.namesForSerialization(emptySet()) } }

/**
 * The annotations Jackson 3's `findNameForSerialization` finds a member's name from: `@JsonGetter` and `@JsonProperty`,
 * with or without a value, and those it infers one from (`ANNOTATIONS_TO_INFER_SER`).
 */
private val SERIALIZATION_NAMING_MARKS = setOf(
    "com.fasterxml.jackson.annotation.JsonGetter",
    JsonProperty::class.java.name,
    "tools.jackson.databind.annotation.JsonSerialize",
    "com.fasterxml.jackson.annotation.JsonSerializeAs",
    "com.fasterxml.jackson.annotation.JsonView",
    "com.fasterxml.jackson.annotation.JsonFormat",
    "com.fasterxml.jackson.annotation.JsonTypeInfo",
    "com.fasterxml.jackson.annotation.JsonRawValue",
    "com.fasterxml.jackson.annotation.JsonUnwrapped",
    "com.fasterxml.jackson.annotation.JsonBackReference",
    "com.fasterxml.jackson.annotation.JsonManagedReference",
)

/** Whether this annotation is one of [SERIALIZATION_NAMING_MARKS], or a bundle carrying one at any depth. */
private fun KSAnnotation.namesForSerialization(seen: Set<KSDeclaration>): Boolean {
    if (SERIALIZATION_NAMING_MARKS.any { isOf(it) }) return true
    val bundle = annotationType.resolve().declaration
    return bundle !in seen && bundle.annotations.any { it.isOf(JacksonAnnotationsInside::class.java.name) } &&
        bundle.annotations.any { it.namesForSerialization(seen + bundle) }
}

/**
 * Whether a getter of this property, its own or one it overrides, is marked `@JsonAnyGetter` (#7761): Jackson writes
 * the map's entries in the property's place, under whatever name the property has, and no key of it.
 */
internal fun KSPropertyDeclaration.jsonAnyGetterByGetter(problems: MutableList<String>): Boolean =
    jsonAnyGetterAt(declarations().mapNotNull { it.getter }.toList(), problems)

/**
 * Whether this property's field is marked `@JsonAnyGetter`, on the property or its constructor parameter, of it or of
 * a declaration it overrides (#7761). Jackson takes the property of the field's own name as the entries' place: one
 * renamed (`@JsonProperty`, `@JsonNaming`) is written as any other, the entries beside it.
 */
internal fun KSPropertyDeclaration.jsonAnyGetterByField(problems: MutableList<String>): Boolean =
    jsonAnyGetterAt(
        declarations().flatMap { declaration -> declaration.ownHolders().filterNot { it == declaration.getter } }.toList(),
        problems,
    )

/**
 * Whether the nearest mark at one of [sites] makes the member an any-getter: a `@JsonAnyGetter` not disabled
 * (`enabled = false`), or one an annotation bundles (`@JacksonAnnotationsInside`, at any depth).
 */
internal fun jsonAnyGetterAt(sites: List<KSAnnotated>, problems: MutableList<String>): Boolean =
    sites.firstNotNullOfOrNull { it.anyGetterMark(problems) } == true

/** This function and the functions it overrides, nearest first, as Jackson merges a method's annotations. */
internal fun KSFunctionDeclaration.overriddenChain(): List<KSFunctionDeclaration> =
    generateSequence(this) { it.findOverridee() as? KSFunctionDeclaration }.toList()

/**
 * The names of the functions of this class Jackson takes as an any-getter, by a mark of theirs or of a function they
 * override, that are no property's getter (a Kotlin `fun sku()`): Jackson writes such an any-getter's entries in the
 * place of the property of its name, `sku`, and no key of that property (#7761).
 */
internal fun KSClassDeclaration.jsonAnyGetterNames(problems: MutableList<String>): Set<String> =
    getAllFunctions().filter { jsonAnyGetterAt(it.overriddenChain(), problems) }
        .mapTo(HashSet()) { it.simpleName.asString() }

/**
 * The properties this class's `@JsonIgnoreProperties` names, which Jackson writes none of: the class's own, else the
 * nearest supertype's, as Jackson finds a class annotation (#7704), a supertype written through a type alias being the
 * alias's class ([selfAndSupertypes]). Its `allowGetters` is not read: the state schema leaves the names out whatever
 * it says, and the constants follow the schema.
 */
internal fun KSClassDeclaration.jsonIgnoredProperties(problems: MutableList<String>): Set<String> {
    val owner = selfAndSupertypes()
        .firstOrNull { it.annotations.any { annotation -> annotation.isOf(JsonIgnoreProperties::class.java.name) } }
        ?: return emptySet()
    val arguments = owner.argumentsOf(JsonIgnoreProperties::class, problems) ?: return emptySet()
    return arguments.strings(AnnotationArguments.VALUE).toSet()
}

/**
 * Whether this class or interface lists alternatives: a `@JsonSubTypes` on the declaration itself, written by its name
 * or through a type alias, with two or more entries. That is what the Manifest's generator reads of the compiled class
 * (`PolymorphicTypes.listsSubtypes`) and writes as `anyOf` of the classes listed, one per entry, a class listed twice
 * counted twice, which holds no query path below the property (#7869). A type listing one entry is written as that
 * class alone (`allOf` of it), whose paths the state schema holds, and one listing none as itself: neither is this. A
 * supertype's `@JsonSubTypes` is not read, nor one an annotation bundles (`@JacksonAnnotationsInside`): the generator's
 * rule reads neither. Only the entries are counted, as KSP lists them, so no argument's value is taken from here.
 */
internal fun KSClassDeclaration.jsonListsAlternatives(): Boolean {
    val listed = annotations.firstOrNull { it.isOf(JsonSubTypes::class.java.name) } ?: return false
    val entries = listed.arguments.firstOrNull { it.name?.asString() == AnnotationArguments.VALUE }?.value
    return entries is List<*> && entries.size >= 2
}

/**
 * This class and its supertypes, each once, in the order Jackson finds a class annotation among them (#7851): the class,
 * then each interface it lists with its own super-interfaces, depth first, then its superclass the same way, a type
 * already found skipped with its supertypes; `Any` is none. A supertype written through a type alias is the alias's
 * class, which KSP gives as the alias.
 */
internal fun KSClassDeclaration.selfAndSupertypes(): Sequence<KSClassDeclaration> {
    val found = linkedMapOf<String, KSClassDeclaration>()
    fun KSClassDeclaration.direct(): List<KSClassDeclaration> =
        superTypes.mapNotNull { it.resolve().declaration.classOf() }.toList()

    fun interfaces(type: KSClassDeclaration) {
        if (found.putIfAbsent(type.binaryName(), type) != null) return
        type.direct().filter { it.classKind == ClassKind.INTERFACE }.forEach(::interfaces)
    }

    fun types(type: KSClassDeclaration?) {
        if (type == null || type.qualifiedName?.asString() in OBJECTS) return
        if (found.putIfAbsent(type.binaryName(), type) != null) return
        val direct = type.direct()
        direct.filter { it.classKind == ClassKind.INTERFACE }.forEach(::interfaces)
        types(direct.firstOrNull { it.classKind != ClassKind.INTERFACE })
    }
    types(this)
    return found.values.asSequence()
}

/** The root class, which Jackson reads no annotation of. */
private val OBJECTS = setOf("kotlin.Any", "java.lang.Object")

/**
 * Where an annotation of this property stands when Jackson writes the class [owner], as Jackson reads a member with
 * those it overrides ([declarations]), each with what the compiler reads there: where Jackson reads a name for [owner]
 * ([namedHoldersIn], [AnnotationPlace.NAMED]); its setter ([AnnotationPlace.SETTER]); and the primary constructor
 * parameters of its name Jackson may or may not take ([AnnotationPlace.PARAMETER]). Those are the marks of a
 * superclass's whose field is the property's ([fieldDeclarations]) that the module does not compile onto that field
 * ([ParameterMarks]), and [owner]'s when it does not take that constructor as its creator: for a
 * property it inherits, the state's schema describing the property under its declaring class's name where Jackson
 * writes the parameter's, or when another creator is marked `@JsonCreator`. A superclass's whose field a nearer
 * declaration hides marks nothing Jackson reads.
 */
internal fun KSPropertyDeclaration.annotationSites(
    owner: KSClassDeclaration,
): List<Pair<KSAnnotated, AnnotationPlace>> {
    val named = namedHoldersIn(owner)
    val name = simpleName.asString()
    val fieldParameters = fieldDeclarations().mapNotNull { declaration ->
        (declaration.parentDeclaration as? KSClassDeclaration)?.constructorParameter(name)
    }
    val parameters = fieldParameters.filterNot { it in named }.map { ParameterMarks(it, onField = false) } +
        listOfNotNull(owner.constructorParameter(name)?.takeIf { it !in named && it !in fieldParameters })
    return named.map { it to AnnotationPlace.NAMED } +
        parameters.map { it to AnnotationPlace.PARAMETER } +
        declarations().flatMap { declaration ->
            listOfNotNull(declaration.setter, declaration.setter?.parameter).map { it to AnnotationPlace.SETTER }
        }
}

/**
 * Where Jackson reads this property's name when it writes the class [owner], nearest first: the getter of each
 * declaration, as Jackson reads a method with those it overrides; the field of those declarations whose field it is,
 * up to the nearest that declares one, a field declared anew hiding a supertype's and its mark, with the marks their
 * class's primary constructor parameter compiles onto that field ([ParameterMarks]); and [owner]'s primary constructor
 * parameter of its name, all its marks, when [owner] declares the property and takes that constructor as its creator,
 * marking no other `@JsonCreator`.
 */
private fun KSPropertyDeclaration.namedHoldersIn(owner: KSClassDeclaration): List<KSAnnotated> {
    val chain = declarations().toList()
    val fields = fieldDeclarations()
    val name = simpleName.asString()
    val own = chain.first().let { it.parentDeclaration == owner && (it.findOverridee() == null || it.declaresField()) }
    val parameter = owner.constructorParameter(name)?.takeIf { own && !owner.marksOtherCreator() }
    return chain.flatMap { declaration ->
        val field = declaration.takeIf { it in fields }
        val fieldMarks = field?.let { (it.parentDeclaration as? KSClassDeclaration)?.constructorParameter(name) }
            ?.takeIf { it != parameter }
            ?.let { ParameterMarks(it, onField = true) }
        listOfNotNull(field, declaration.getter, parameter.takeIf { declaration == chain.first() }, fieldMarks)
    }
}

/**
 * The marks of a primary constructor parameter that the compiler compiles onto the property's field ([onField]), which
 * Jackson reads with the field, or the others, which reach the property only where Jackson links the parameter: those
 * with no use-site target on a Kotlin `val` or `var` parameter (Kotlin 2.4 puts them on the parameter and the field),
 * against a `@param:` one, a plain parameter's or a Java constructor's. A library's carry no target either way.
 */
internal class ParameterMarks(
    val parameter: KSValueParameter,
    private val onField: Boolean,
) : KSAnnotated by parameter {
    override val annotations: Sequence<KSAnnotation>
        get() = parameter.annotations.filter { parameter.compilesOntoField(it) == onField }
}

private fun KSValueParameter.compilesOntoField(annotation: KSAnnotation): Boolean = when (origin) {
    Origin.KOTLIN -> (isVal || isVar) && annotation.useSiteTarget == null
    Origin.KOTLIN_LIB -> annotation.useSiteTarget == null
    else -> false
}

/**
 * The parameters of the creators Jackson may take for this class other than its primary constructor, by name
 * ([AnnotationPlace.PARAMETER]): its other constructors, its static functions (a Java class's) and its companion
 * object's functions. Jackson links a constructor's parameter to the property of its name, a constructor marked
 * `@JsonCreator` or not, and a factory's (`@JsonCreator`, a companion's `@JvmStatic` one), and takes its marks as the
 * property's: a name there renames the property, which the compiler does not read. Every static and companion
 * function is counted, a factory's among them: a mark on a parameter of no creator costs at most a constant. An
 * instance function is never a creator, a data class's `copy` among them, whose parameters carry the primary
 * constructor's marks.
 */
internal fun KSClassDeclaration.parameterSites(): Map<String, List<KSValueParameter>> =
    otherCreators()
        .flatMap { it.parameters.asSequence() }
        .mapNotNull { parameter -> parameter.name?.asString()?.let { name -> name to parameter } }
        .groupBy({ it.first }, { it.second })

/** The functions Jackson may take as this class's creator besides its primary constructor ([parameterSites]). */
private fun KSClassDeclaration.otherCreators(): Sequence<KSFunctionDeclaration> {
    val own = declarations.filterIsInstance<KSFunctionDeclaration>()
        .filter { it != primaryConstructor && (it.isConstructor() || Modifier.JAVA_STATIC in it.modifiers) }
    val companion = declarations.filterIsInstance<KSClassDeclaration>().filter { it.isCompanionObject }
        .flatMap { it.declarations.filterIsInstance<KSFunctionDeclaration>() }
        .filterNot { it.isConstructor() }
    return own + companion
}

/** Whether another creator of this class is marked `@JsonCreator`, which Jackson takes over the primary constructor. */
private fun KSClassDeclaration.marksOtherCreator(): Boolean =
    otherCreators().any { creator -> creator.annotations.any { it.isOf(JsonCreator::class.java.name) } }

/**
 * The bean setter of the property [name] this class has, its own or inherited: a function of one parameter named
 * `set` and the name (`setCity`), as Jackson's default takes it, whatever its visibility (a Java bean's, or a Kotlin
 * class's beside a `val`); null when it has none. A Kotlin property's own setter is no function KSP lists here.
 */
internal fun KSClassDeclaration.beanSetter(name: String): KSFunctionDeclaration? =
    getAllFunctions().firstOrNull { it.parameters.size == 1 && it.beanName(SET) == name }

private const val GETTER = "getter"
private const val SETTER = "setter"
private const val FIELD = "field"
private const val ENABLED = "enabled"
private const val ACCESS = "access"
private const val GET = "get"
private const val IS = "is"
private const val SET = "set"
private val BOOLEANS = setOf("kotlin.Boolean", "java.lang.Boolean")
private val WRITE_ONLY = JsonProperty.Access.WRITE_ONLY.name

/**
 * The first of these declarations whose [site] carries an access mark, with the mark ([accessMark]); null when none
 * does.
 */
private fun <T> List<T>.accessMark(
    problems: MutableList<String>,
    site: (T) -> KSAnnotated?,
): Pair<T, String>? = firstNotNullOfOrNull { declaration ->
    site(declaration)?.accessMark(problems)?.let { declaration to it }
}

/**
 * The `access` of the `@JsonProperty` Jackson takes at this declaration: the one declared last, a bundle's
 * (`@JacksonAnnotationsInside`, at any depth) counted where the bundle stands, as Jackson's collector lets an annotation
 * override one declared before it (`@JsonProperty("pinCode") @Secret` is `Secret`'s, `@Secret @JsonProperty("pinCode")`
 * the rename's); null when there is none.
 */
private fun KSAnnotated.accessMark(problems: MutableList<String>): String? =
    annotations.lastAccess(this, problems, emptySet())

/** The `access` of the last `@JsonProperty` among these annotations of [holder], [seen] the bundles on the way. */
private fun Sequence<KSAnnotation>.lastAccess(
    holder: KSAnnotated,
    problems: MutableList<String>,
    seen: Set<KSDeclaration>,
): String? = fold(null as String?) { mark, annotation -> annotation.accessOf(holder, problems, seen) ?: mark }

/** The `access` this annotation of [holder] says: a `@JsonProperty`'s, or the last one it bundles; null for none. */
private fun KSAnnotation.accessOf(
    holder: KSAnnotated,
    problems: MutableList<String>,
    seen: Set<KSDeclaration>,
): String? {
    if (isOf(JsonProperty::class.java.name)) return holder.argumentsOf(JsonProperty::class, problems)?.enumName(ACCESS)
    val bundle = annotationType.resolve().declaration
    if (bundle in seen || bundle.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) return null
    return bundle.annotations.lastAccess(bundle, problems, seen + bundle)
}

/**
 * Whether this declaration holds a field of its own: one declared here, or an override its class declares anew. A
 * property a class inherits with its type substituted is a member KSP gives the class (an override of another origin
 * than its class's, a library's), whose field is the supertype's: not one of its own.
 */
private fun KSPropertyDeclaration.declaresField(): Boolean =
    hasBackingField &&
        (findOverridee() == null || Modifier.OVERRIDE in modifiers && origin == parentDeclaration?.origin)

/** The value of this declaration's `@JsonAnyGetter`'s `enabled`, else that of one an annotation of it bundles. */
private fun KSAnnotated.anyGetterMark(problems: MutableList<String>): Boolean? =
    argumentsOf(JsonAnyGetter::class, problems)?.boolean(ENABLED)
        ?: annotations.firstNotNullOfOrNull { it.bundledAnyGetter(problems, emptySet()) }

/** The `enabled` of the `@JsonAnyGetter` this annotation bundles, at any depth; null when it bundles none. */
private fun KSAnnotation.bundledAnyGetter(problems: MutableList<String>, seen: Set<KSDeclaration>): Boolean? {
    val bundle = annotationType.resolve().declaration
    if (bundle in seen || bundle.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) return null
    return bundle.argumentsOf(JsonAnyGetter::class, problems)?.boolean(ENABLED)
        ?: bundle.annotations.firstNotNullOfOrNull { it.bundledAnyGetter(problems, seen + bundle) }
}

/** The value of this declaration's mark: its own `@JsonIgnore`'s, else that of one an annotation of it bundles. */
private fun KSAnnotated.ignoreMark(problems: MutableList<String>): Boolean? =
    argumentsOf(JsonIgnore::class, problems)?.boolean(AnnotationArguments.VALUE)
        ?: annotations.firstNotNullOfOrNull { it.bundledIgnore(problems, emptySet()) }

/**
 * The value of the `@JsonIgnore` this annotation bundles, its class being marked `@JacksonAnnotationsInside`, at any
 * depth ([seen] the bundles already on the way); null when it bundles none.
 */
private fun KSAnnotation.bundledIgnore(problems: MutableList<String>, seen: Set<KSDeclaration>): Boolean? {
    val bundle = annotationType.resolve().declaration
    if (bundle in seen || bundle.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) return null
    return bundle.argumentsOf(JsonIgnore::class, problems)?.boolean(AnnotationArguments.VALUE)
        ?: bundle.annotations.firstNotNullOfOrNull { it.bundledIgnore(problems, seen + bundle) }
}

/**
 * Where a Jackson annotation of this property stands, nearest first: those of this property and of each declaration
 * it overrides ([declarations]), as Jackson reads a member with the members it overrides.
 */
private fun KSPropertyDeclaration.jacksonHolders(): List<KSAnnotated> =
    declarations().flatMap { it.ownHolders() }.toList()

/**
 * The declarations whose field is this property's, nearest first: up to the nearest that declares a field of its own,
 * which hides a supertype's.
 */
private fun KSPropertyDeclaration.fieldDeclarations(): List<KSPropertyDeclaration> {
    val chain = declarations().toList()
    return chain.indexOfFirst { it.declaresField() }.let { if (it < 0) chain else chain.take(it + 1) }
}

/** Where a Jackson annotation of a declaration stands: the property, its getter and its constructor parameter. */
private fun KSPropertyDeclaration.ownHolders(): List<KSAnnotated> =
    listOfNotNull(this, getter, (parentDeclaration as? KSClassDeclaration)?.constructorParameter(simpleName.asString()))

/** The parameter of this class's primary constructor named [name], a property's or a plain one; null for none. */
private fun KSClassDeclaration.constructorParameter(name: String): KSValueParameter? =
    primaryConstructor?.parameters?.firstOrNull { it.name?.asString() == name }

/**
 * The property name Jackson's default gives a function named [prefix] and a name (`getPin`, `pin`; `getURL`, `URL`);
 * null for a function of another name.
 */
private fun KSFunctionDeclaration.beanName(prefix: String): String? {
    val base = simpleName.asString().takeIf { it.length > prefix.length && it.startsWith(prefix) }
        ?.substring(prefix.length) ?: return null
    return when {
        base[0] == base[0].lowercaseChar() || base.length > 1 && base[1].isUpperCase() -> base
        else -> base.replaceFirstChar(Char::lowercaseChar)
    }
}
