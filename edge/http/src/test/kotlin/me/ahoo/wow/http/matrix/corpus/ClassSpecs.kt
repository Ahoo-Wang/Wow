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

package me.ahoo.wow.http.matrix.corpus

/** Where an annotation of a property stands: of a record, on its component ([FIELD]) or its accessor ([GETTER]). */
internal enum class Site { FIELD, GETTER, PARAM }

/** An annotation at a [site] of a property: its [text] after the `@`, which Kotlin and Java write alike. */
internal class Mark(val site: Site, val text: String)

/** What a class holds in a property its creator gives no value. */
internal enum class Initial {
    /** Nothing: its creator gives one. */
    NONE,

    /** `null`, the property's type nullable. */
    NULL,

    /** An empty string or container. */
    EMPTY,

    /** A value of its own, which nothing marks. */
    FILLED,

    /** An instance of the property's class, built with no argument. */
    BUILT,
}

/** A property as either emitter writes it: a [container] of [element]s, of a value type where they are [wrapped]. */
internal class PropertySpec(
    val name: String,
    val element: String = TEXT,
    val container: Container = Container.SCALAR,
    val initial: Initial = Initial.NONE,
    val marks: List<Mark> = emptyList(),
    val wrapped: Boolean = false,
    /** Whether it overrides the getter of an interface of its class. */
    val overrides: Boolean = false,
    /** The distinct default sentinel written for [Initial.FILLED] marked properties. */
    val defaultValue: String? = null,
) {
    /** Its type, written alike in Kotlin and Java, but for what is nullable. */
    val type: String
        get() = when (container) {
            Container.SCALAR -> element
            Container.LIST -> "List<$element>"
            Container.MAP -> "Map<String, $element>"
        }

    fun marksAt(site: Site): List<String> = marks.filter { it.site == site }.map { it.text }

    companion object {
        const val TEXT = "String"
    }
}

/** A class as either emitter writes it, in its [form]; [snakeCase] when `@JsonNaming` names its properties. */
internal class ClassSpec(
    val name: String,
    val form: Form,
    val properties: List<PropertySpec>,
    val interfaces: List<String> = emptyList(),
    val snakeCase: Boolean = false,
)

/** The names of the generated classes that every case writes alike. */
internal object Names {
    /** The payload's class. */
    const val ROOT = "Root"

    /** The class that holds the marked properties where the root does not. */
    const val PART = "Part"

    /** The interface the payload holds the part by, and its other subtype, which marks nothing. */
    const val CHOICE = "Choice"
    const val OTHER = "Other"

    /** The interface whose getters are marked. */
    const val VAULT = "Vault"

    /** The value type of [protection]'s values, marked itself. */
    fun valueTypeOf(protection: Protection): String = when (protection) {
        Protection.DISPLAY -> "DisplayText"
        Protection.CONFIDENTIAL -> "ConfidentialText"
        Protection.WRITE_ONLY -> error("A write-only mark is a property's.")
    }

    /** The annotation class that carries [protection]'s mark. */
    fun bundleOf(protection: Protection): String = when (protection) {
        Protection.DISPLAY -> "DisplayMark"
        Protection.CONFIDENTIAL -> "ConfidentialMark"
        Protection.WRITE_ONLY -> "HiddenMark"
    }
}

/** The annotations the emitters write, by their text after the `@`. */
internal object MarkTexts {
    const val WRITE_ONLY_ACCESS = "access = JsonProperty.Access.WRITE_ONLY"
    const val REQUIRED = "required = true"

    fun jsonProperty(arguments: List<String>): String = "JsonProperty(${arguments.joinToString()})"

    fun sensitive(protection: Protection): String = "Sensitive(level = SensitivityLevel.${protection.name})"

    /** [protection]'s mark itself, where nothing else of `@JsonProperty` stands. */
    fun of(protection: Protection): String =
        if (protection == Protection.WRITE_ONLY) jsonProperty(listOf(WRITE_ONLY_ACCESS)) else sensitive(protection)
}

/** The classes of [case]'s payload, the part first. */
internal fun classesOf(case: CorpusCase): List<ClassSpec> {
    val marked = leavesOf(case).map { LeafSpecs(case, it).property() }
    val vault = listOf(Names.VAULT).filter { case.place == Place.INHERITED }
    val snakeCase = case.rename == Rename.JSON_NAMING
    val own = listOf(plain("note", case.form), plain("decoy", case.form))
    if (case.nesting == Nesting.ROOT) return listOf(ClassSpec(Names.ROOT, case.form, own + marked, vault, snakeCase))
    val choice = listOf(Names.CHOICE).filter { case.poly != Poly.NONE }
    val part = ClassSpec(Names.PART, case.form, listOf(plain("tag", case.form)) + marked, choice + vault, snakeCase)
    return listOf(part, holderOf(case, choice.firstOrNull() ?: Names.PART))
}

/** The root that holds the case's part as [held]. An unwrapped member is Kotlin's: a Java one may be null (R14). */
private fun holderOf(case: CorpusCase, held: String): ClassSpec {
    val container = when (case.nesting) {
        Nesting.LIST -> Container.LIST
        Nesting.MAP -> Container.MAP
        else -> Container.SCALAR
    }
    val unwrapped = case.nesting == Nesting.UNWRAPPED
    val form = if (unwrapped) Form.KOTLIN_DATA else case.form
    val holder = PropertySpec(
        name = if (container == Container.SCALAR) "part" else "parts",
        element = held,
        container = container,
        initial = when {
            form != Form.KOTLIN_BODY -> Initial.NONE
            container == Container.SCALAR -> Initial.BUILT
            else -> Initial.EMPTY
        },
        marks = if (unwrapped) listOf(Mark(Site.FIELD, "JsonUnwrapped")) else emptyList(),
    )
    return ClassSpec(Names.ROOT, form, listOf(plain("note", form), plain("decoy", form), holder))
}

/** A string nothing marks, which a class of [form] requires where it can. */
private fun plain(name: String, form: Form): PropertySpec =
    PropertySpec(name, initial = if (form == Form.KOTLIN_BODY) Initial.EMPTY else Initial.NONE)

/** The property of [leaf] in [case]'s fixture: where its mark, its name and what leaves it out are declared. */
private class LeafSpecs(private val case: CorpusCase, private val leaf: Leaf) {
    /** A companion is marked in one way whatever the case: on its field. */
    private val place = if (leaf.companion) Place.FIELD else case.place
    private val isWriteOnly = leaf.protection == Protection.WRITE_ONLY

    /** A record's component is the one site its field, its accessor and its creator's parameter all read. */
    private val isRecord = case.form == Form.JAVA_RECORD
    private val isRequired = isRecord && case.omission == Omission.REQUIRED

    fun property(): PropertySpec = PropertySpec(
        name = leaf.name,
        element = if (place == Place.VALUE_TYPE) Names.valueTypeOf(leaf.protection) else PropertySpec.TEXT,
        container = if (leaf.companion) Container.SCALAR else case.container,
        initial = when (case.omission) {
            Omission.REQUIRED -> Initial.NONE
            Omission.NON_NULL -> Initial.NULL
            Omission.DEFAULTED -> Initial.FILLED
            Omission.NON_EMPTY -> Initial.EMPTY
        },
        marks = listOfNotNull(ownMark()) + Site.entries.mapNotNull(::jsonPropertyAt) + listOfNotNull(inclusion()),
        wrapped = place == Place.VALUE_TYPE,
        overrides = place == Place.INHERITED,
        defaultValue = leaf.defaultSentinel,
    )

    /** The mark where it is an annotation of its own: a write-only one is an argument of `@JsonProperty`. */
    private fun ownMark(): Mark? = when (place) {
        Place.META -> Mark(Site.FIELD, Names.bundleOf(leaf.protection))
        Place.FIELD -> Mark(Site.FIELD, MarkTexts.sensitive(leaf.protection)).takeIf { !isWriteOnly }
        Place.GETTER -> Mark(Site.GETTER, MarkTexts.sensitive(leaf.protection)).takeIf { !isWriteOnly }
        Place.INHERITED, Place.VALUE_TYPE, Place.PARAM -> null
    }

    /** The one `@JsonProperty` at [site]: its rename, its access and, on a record's component, that it is required. */
    private fun jsonPropertyAt(site: Site): Mark? {
        val arguments = listOfNotNull(
            "value = \"${leaf.wireName}\"".takeIf { isRenamed() && site in renameSites() },
            MarkTexts.WRITE_ONLY_ACCESS.takeIf { isWriteOnly && site == accessSite() },
            // A write-only bundle says it itself: Jackson keeps one @JsonProperty of a site.
            MarkTexts.REQUIRED.takeIf {
                isRequired && site == Site.FIELD && !(isWriteOnly && place == Place.META)
            },
        )
        return if (arguments.isEmpty()) null else Mark(site, MarkTexts.jsonProperty(arguments))
    }

    private fun isRenamed(): Boolean = case.rename == Rename.JSON_PROPERTY && !leaf.companion

    private fun accessSite(): Site? = when (place) {
        Place.FIELD -> Site.FIELD
        Place.GETTER -> Site.GETTER
        Place.PARAM -> Site.PARAM
        Place.INHERITED, Place.META, Place.VALUE_TYPE -> null
    }

    /** Beside the write-only access where there is one; also on the reader site when a getter is write-only. */
    private fun renameSites(): Set<Site> = when {
        isRecord || place == Place.INHERITED -> setOf(Site.FIELD)
        isWriteOnly && place == Place.GETTER -> setOf(
            Site.GETTER,
            if (case.form == Form.KOTLIN_DATA) Site.PARAM else Site.FIELD,
        )
        else -> setOf(accessSite() ?: Site.GETTER)
    }

    private fun inclusion(): Mark? {
        val value = when (case.omission) {
            Omission.NON_NULL -> "NON_NULL"
            Omission.NON_EMPTY -> "NON_EMPTY"
            Omission.REQUIRED, Omission.DEFAULTED -> return null
        }
        return Mark(if (case.form.isJava) Site.FIELD else Site.GETTER, "JsonInclude(JsonInclude.Include.$value)")
    }
}
