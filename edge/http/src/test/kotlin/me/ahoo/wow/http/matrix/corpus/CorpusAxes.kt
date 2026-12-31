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

import me.ahoo.wow.test.matrix.MatrixKey

/** How the class that holds the marked properties is written. */
internal enum class Form {
    /** A Kotlin data class: every property a parameter of its constructor. */
    KOTLIN_DATA,

    /** A Kotlin class of `var`s in its body, built with no argument. */
    KOTLIN_BODY,

    /** A Java record. */
    JAVA_RECORD,

    /** A final Java class of private fields with getters. */
    JAVA_BEAN,
    ;

    val isJava: Boolean get() = this == JAVA_RECORD || this == JAVA_BEAN
}

/** How the marked property gets its name in JSON. */
internal enum class Rename { NONE, JSON_PROPERTY, JSON_NAMING }

/** What stands for a marked value the JSON leaves out. */
internal enum class Omission {
    /** Nothing: the class requires it. */
    REQUIRED,

    /** `null`, which `@JsonInclude(NON_NULL)` leaves out. */
    NON_NULL,

    /** A default of the class's, always written. */
    DEFAULTED,

    /** An empty default, which `@JsonInclude(NON_EMPTY)` leaves out. */
    NON_EMPTY,
}

/** Where the class that holds the marked properties stands in the payload. */
internal enum class Nesting { ROOT, OBJECT, LIST, MAP, UNWRAPPED }

/** How the payload holds that class as one of an interface's subtypes, by where the type id is written. */
internal enum class Poly { NONE, PROPERTY, WRAPPER_OBJECT }

/** The mark the case is about. */
internal enum class Kind { SENSITIVE, WRITE_ONLY }

/** Where the mark is declared. */
internal enum class Place {
    FIELD,
    GETTER,

    /** On the getter of an interface the property overrides, and not on the property. */
    INHERITED,

    /** On an annotation class the property carries. */
    META,

    /** On the class of the property's values. */
    VALUE_TYPE,

    /** On the constructor's parameter alone. */
    PARAM,
}

/** What the marked property holds its values in. */
internal enum class Container { SCALAR, LIST, MAP }

/** The sensitivity levels the case's `@Sensitive` values have, a write-only case's beside its write-only one. */
internal enum class Level { BOTH, CONFIDENTIAL, DISPLAY }

/**
 * One generated fixture: a value of each axis, and its [number] among the selected ones, from 1 (0 before it is
 * selected), which names its package and its values.
 */
internal data class CorpusCase(
    val form: Form,
    val rename: Rename,
    val omission: Omission,
    val nesting: Nesting,
    val poly: Poly,
    val kind: Kind,
    val place: Place,
    val container: Container,
    val level: Level,
    val number: Int = 0,
) : MatrixKey {
    /** The values of the axes, in the order the selection takes them. */
    val values: List<Enum<*>>
        get() = listOf(form, rename, omission, nesting, poly, kind, place, container, level)

    override val key: String get() = "$packageName ${values.joinToString("/")}"

    /** The package of its generated classes. */
    val packageName: String get() = "corpus.c%02d".format(number)

    /**
     * Whether the payload is of the plainest shape, one a sink publishes as its own text once nothing of it is marked,
     * for the masks then change nothing of it: final classes of strings, no union, no unwrapping and no value type.
     */
    val isFastPathShaped: Boolean
        get() = kind == Kind.SENSITIVE && container == Container.SCALAR && poly == Poly.NONE &&
            place != Place.VALUE_TYPE && (nesting == Nesting.ROOT || nesting == Nesting.OBJECT)

    /** Whether a schedule's command of it is answered null: its write-only value is below a union. */
    val isAnsweredNull: Boolean get() = kind == Kind.WRITE_ONLY && poly != Poly.NONE

    /** Whether its JSON may leave the marked values out, so that it has an instance without them. */
    val isSparse: Boolean get() = omission != Omission.REQUIRED

    /** How many times the payload holds the class of the marked properties. */
    val parts: Int get() = if (nesting == Nesting.LIST || nesting == Nesting.MAP) SEVERAL else 1

    /** How many values one marked property holds. */
    val elements: Int get() = if (container == Container.SCALAR) 1 else SEVERAL

    override fun toString(): String = key

    private companion object {
        const val SEVERAL = 2
    }
}

/** A combination of axis values that is no fixture, [why], and the cases that hold it. */
private class Exclusion(val why: String, val holds: CorpusCase.() -> Boolean)

private val EXCLUSIONS: List<Exclusion> = listOf(
    Exclusion("a payload has one class at its root, and Jackson unwraps no value with a type id") {
        (nesting == Nesting.ROOT || nesting == Nesting.UNWRAPPED) && poly != Poly.NONE
    },
    Exclusion("@Sensitive has no parameter target") { place == Place.PARAM && kind == Kind.SENSITIVE },
    Exclusion("only a Kotlin constructor's property takes a @param: mark") {
        place == Place.PARAM && form != Form.KOTLIN_DATA
    },
    Exclusion("a write-only mark is a property's, never a value type's") {
        place == Place.VALUE_TYPE && kind == Kind.WRITE_ONLY
    },
    Exclusion("the build refuses @Sensitive on a container of plain strings (R01, R02)") {
        kind == Kind.SENSITIVE && container != Container.SCALAR && place != Place.VALUE_TYPE
    },
    Exclusion("a class built with no argument requires nothing") {
        omission == Omission.REQUIRED && (form == Form.KOTLIN_BODY || form == Form.JAVA_BEAN)
    },
    Exclusion("a record's component has no default") {
        form == Form.JAVA_RECORD && (omission == Omission.DEFAULTED || omission == Omission.NON_EMPTY)
    },
    Exclusion("a value of a value type is never empty") {
        omission == Omission.NON_EMPTY && container == Container.SCALAR && place == Place.VALUE_TYPE
    },
    Exclusion("Jackson keeps one of a write-only bundle and a @JsonProperty rename") {
        kind == Kind.WRITE_ONLY && place == Place.META && rename == Rename.JSON_PROPERTY
    },
)

/** Why no fixture can be of [case]'s values together; null when one can. */
internal fun undeclarable(case: CorpusCase): String? = EXCLUSIONS.firstOrNull { it.holds(case) }?.why
