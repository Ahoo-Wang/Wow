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
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.google.devtools.ksp.isConstructor
import com.google.devtools.ksp.symbol.ClassKind
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSPropertyDeclaration
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.PropertyNamingStrategy
import tools.jackson.databind.annotation.JsonNaming

// What Jackson, and so Wow's JSON, names a property and where its annotations stand: wire names, @JsonNaming,
// annotation sites, creator parameters, and hierarchy traversal. Visibility/ignore/write-only/any-getter rules live in
// JacksonVisibility.kt.

/**
 * The name Jackson writes this property under when it writes the class [owner]: at the sites Jackson reads a name at
 * for [owner] ([namedHoldersIn]).
 */
internal fun KSPropertyDeclaration.wireNameIn(
    owner: KSClassDeclaration,
    problems: MutableList<String>,
    naming: PropertyNamingStrategies.NamingBase?,
    languageVersion: KotlinVersion,
    inheritParameter: Boolean = false,
): String = wireNameAt(
    simpleName.asString(),
    namedHoldersIn(owner, languageVersion, inheritParameter),
    problems,
    naming,
)

/**
 * The name Jackson writes the member [name], whose annotations stand at [sites] (nearest first), under: the last
 * `@JsonProperty` value (direct or via `@JacksonAnnotationsInside` bundle) at each site, taking the first non-empty
 * name across sites, else [name] as the [naming] strategy translates it. A record component's sites are its
 * constructor parameter and its accessor (#6839).
 */
internal fun wireNameAt(
    name: String,
    sites: List<KSAnnotated>,
    problems: MutableList<String>,
    naming: PropertyNamingStrategies.NamingBase?,
): String = sites.mapNotNull { it.lastJsonProperty(problems) { args -> args.string(AnnotationArguments.VALUE) } }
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

/** This function and the functions it overrides, nearest first, as Jackson merges a method's annotations. */
internal fun KSFunctionDeclaration.overriddenChain(): List<KSFunctionDeclaration> =
    generateSequence(this) { it.findOverridee() as? KSFunctionDeclaration }.toList()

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
    languageVersion: KotlinVersion,
): List<Pair<KSAnnotated, AnnotationPlace>> {
    val named = namedHoldersIn(owner, languageVersion)
    val name = simpleName.asString()
    val fieldParameters = fieldDeclarations().mapNotNull { declaration ->
        (declaration.parentDeclaration as? KSClassDeclaration)?.constructorParameter(name)?.let { declaration to it }
    }
    val parameterDecls = fieldParameters.mapTo(HashSet()) { it.second }
    val parameters = fieldParameters.filterNot { (_, param) -> param in named }
        .map { (declaration, param) -> ParameterMarks(param, onField = false, languageVersion, declaration) } +
        listOfNotNull(owner.constructorParameter(name)?.takeIf { it !in named && it !in parameterDecls })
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
 * parameter of its name, all its marks, when [owner] takes that constructor as its creator (marking no other
 * `@JsonCreator`) and either declares the property or [inheritParameter] is true.
 */
private fun KSPropertyDeclaration.namedHoldersIn(
    owner: KSClassDeclaration,
    languageVersion: KotlinVersion,
    inheritParameter: Boolean = false,
): List<KSAnnotated> {
    val chain = declarations().toList()
    val fields = fieldDeclarations()
    val name = simpleName.asString()
    val own = chain.first().let { it.parentDeclaration == owner && (it.findOverridee() == null || it.declaresField()) }
    val parameter = owner.constructorParameter(name)?.takeIf { (inheritParameter || own) && !owner.marksOtherCreator() }
    return chain.flatMap { declaration ->
        val field = declaration.takeIf { it in fields }
        val fieldParam = field?.let { (it.parentDeclaration as? KSClassDeclaration)?.constructorParameter(name) }
            ?.takeIf { it != parameter }
        val fieldSite = field?.fieldSite(fieldParam, languageVersion)
        val fieldMarks = fieldParam?.let { ParameterMarks(it, onField = true, languageVersion, field) }
        listOfNotNull(parameter.takeIf { declaration == chain.first() }, fieldSite, declaration.getter, fieldMarks)
    }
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

private const val SET = "set"

/**
 * The explicit non-empty wire name declared at this site by `@JsonProperty` (direct or via
 * `@JacksonAnnotationsInside` bundle); null when none is declared or its value is empty.
 */
internal fun KSAnnotated.explicitJsonPropertyName(problems: MutableList<String>): String? =
    lastJsonProperty(problems) { args -> args.string(AnnotationArguments.VALUE) }?.takeIf(String::isNotEmpty)

/**
 * The result of [read] on the last `@JsonProperty` at this declaration, descending into `@JacksonAnnotationsInside`
 * bundles in declaration order (matching Jackson's annotation collector); null when there is none.
 */
internal fun KSAnnotated.lastJsonProperty(
    problems: MutableList<String>,
    read: (AnnotationArguments) -> String?,
): String? = annotations.lastJsonProperty(this, problems, emptySet(), read)

/** The result of [read] on the last `@JsonProperty` among these annotations of [holder], [seen] bundles on the way. */
private fun Sequence<KSAnnotation>.lastJsonProperty(
    holder: KSAnnotated,
    problems: MutableList<String>,
    seen: Set<KSDeclaration>,
    read: (AnnotationArguments) -> String?,
): String? = fold(null as String?) { mark, annotation ->
    annotation.jsonPropertyOf(holder, problems, seen, read) ?: mark
}

/** The result of [read] on this `@JsonProperty` of [holder], or the last one it bundles; null for none. */
private fun KSAnnotation.jsonPropertyOf(
    holder: KSAnnotated,
    problems: MutableList<String>,
    seen: Set<KSDeclaration>,
    read: (AnnotationArguments) -> String?,
): String? {
    if (isOf(JsonProperty::class.java.name)) return holder.argumentsOf(JsonProperty::class, problems)?.let(read)
    val bundle = annotationClass()
    if (bundle in seen || bundle.annotations.none { it.isOf(JacksonAnnotationsInside::class.java.name) }) return null
    return bundle.annotations.lastJsonProperty(bundle, problems, seen + bundle, read)
}

/**
 * Whether this declaration holds a field of its own: one declared here, or an override its class declares anew. A
 * property a class inherits with its type substituted is a member KSP gives the class (an override of another origin
 * than its class's, a library's), whose field is the supertype's: not one of its own.
 */
internal fun KSPropertyDeclaration.declaresField(): Boolean =
    hasBackingField &&
        (findOverridee() == null || Modifier.OVERRIDE in modifiers && origin == parentDeclaration?.origin)

/**
 * The declarations whose field is this property's, nearest first: up to the nearest that declares a field of its own,
 * which hides a supertype's.
 */
internal fun KSPropertyDeclaration.fieldDeclarations(): List<KSPropertyDeclaration> {
    val chain = declarations().toList()
    return chain.indexOfFirst { it.declaresField() }.let { if (it < 0) chain else chain.take(it + 1) }
}

/** Where a Jackson annotation of a declaration stands: the property, its getter and its constructor parameter. */
internal fun KSPropertyDeclaration.ownHolders(): List<KSAnnotated> =
    listOfNotNull(this, getter, (parentDeclaration as? KSClassDeclaration)?.constructorParameter(simpleName.asString()))

/** The parameter of this class's primary constructor named [name], a property's or a plain one; null for none. */
internal fun KSClassDeclaration.constructorParameter(name: String): KSValueParameter? =
    primaryConstructor?.parameters?.firstOrNull { it.name?.asString() == name }
