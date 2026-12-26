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

package me.ahoo.wow.manifest.tools.generate

import jakarta.validation.constraints.AssertFalse
import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.DecimalMax
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.Negative
import jakarta.validation.constraints.NegativeOrZero
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Null
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import me.ahoo.wow.manifest.tools.schema.WireTypes
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/**
 * Writes the Jakarta Bean Validation constraints of a property as the validation keywords of its schema: `@NotBlank` is
 * `minLength: 1`, `@Size` the length of a text or the count of a container's items, `@Positive` `exclusiveMinimum: 0`,
 * `@Pattern` the `pattern`. They decide neither whether a body may leave the property out nor whether it takes null.
 */
internal object ValidationBounds {
    /** Whether the constraints of [annotations] let the property be nothing but null. */
    fun isAlwaysNull(annotations: MemberAnnotations): Boolean =
        listOf(NotNull::class.java, NotBlank::class.java, NotEmpty::class.java)
            .none { annotations.jakarta(it) != null } && annotations.jakarta(Null::class.java) != null

    /** Writes into [words] the constraints of [value], but the count of a map's entries. */
    fun write(words: ObjectNode, value: MemberValue) {
        when {
            value.has(AssertTrue::class.java) -> words.put(SchemaMerging.CONST, true)
            value.has(AssertFalse::class.java) -> words.put(SchemaMerging.CONST, false)
        }
        val bare = value.type.value
        if (CharSequence::class.java.isAssignableFrom(bare.raw)) writeText(words, value)
        writeMinimum(words, value)
        writeMaximum(words, value)
        if (bare.isCollection) writeSize(words, value, "minItems", "maxItems")
    }

    /** Writes into [words] how many entries [value] holds, when it is a map. */
    fun writeCounts(words: ObjectNode, value: MemberValue) {
        if (value.type.value.isMap) writeSize(words, value, "minProperties", "maxProperties")
    }

    private fun writeText(words: ObjectNode, value: MemberValue) {
        writeSize(words, value, MIN_LENGTH, "maxLength")
        if (!words.has(MIN_LENGTH) && value.has(NotBlank::class.java)) words.put(MIN_LENGTH, 1)
        val email = value.find(Email::class.java)
        if (email != null) words.put(WireTypes.FORMAT, "email")
        val pattern = value.find(Pattern::class.java)?.regexp ?: email?.regexp?.takeIf { it != ANY_TEXT }
        pattern?.let { words.put("pattern", it) }
    }

    /** Writes the bounds `@Size`, else `@NotEmpty`, gives [value] under [least] and [most]. */
    private fun writeSize(words: ObjectNode, value: MemberValue, least: String, most: String) {
        val size = value.find(Size::class.java)
        val minimum = size?.min?.takeIf { it > 0 } ?: 1.takeIf { value.has(NotEmpty::class.java) }
        minimum?.let { words.put(least, it) }
        size?.max?.takeIf { it < Int.MAX_VALUE }?.let { words.put(most, it) }
    }

    private fun writeMinimum(words: ObjectNode, value: MemberValue) {
        val decimal = value.find(DecimalMin::class.java)
        val inclusive = value.find(Min::class.java)?.let { BigDecimal(it.value) }
            ?: decimal?.takeIf { it.inclusive }?.let { BigDecimal(it.value) }
            ?: BigDecimal.ZERO.takeIf { value.has(PositiveOrZero::class.java) }
        val exclusive = decimal?.takeIf { !it.inclusive }?.let { BigDecimal(it.value) }
            ?: BigDecimal.ZERO.takeIf { value.has(Positive::class.java) }
        inclusive?.let { words.put("minimum", it) }
        exclusive?.let { words.put("exclusiveMinimum", it) }
    }

    private fun writeMaximum(words: ObjectNode, value: MemberValue) {
        val decimal = value.find(DecimalMax::class.java)
        val inclusive = value.find(Max::class.java)?.let { BigDecimal(it.value) }
            ?: decimal?.takeIf { it.inclusive }?.let { BigDecimal(it.value) }
            ?: BigDecimal.ZERO.takeIf { value.has(NegativeOrZero::class.java) }
        val exclusive = decimal?.takeIf { !it.inclusive }?.let { BigDecimal(it.value) }
            ?: BigDecimal.ZERO.takeIf { value.has(Negative::class.java) }
        inclusive?.let { words.put("maximum", it) }
        exclusive?.let { words.put("exclusiveMaximum", it) }
    }

    /** The [annotation] of the value itself, an item's or an `Optional`'s argument's, else of its property. */
    private fun <A : Annotation> MemberValue.find(annotation: Class<A>): A? =
        argument?.let { annotations.jakartaArgument(annotation, it) }
            ?: if (isItem) null else annotations.jakarta(annotation)

    private fun MemberValue.has(annotation: Class<out Annotation>): Boolean = find(annotation) != null

    private const val MIN_LENGTH = "minLength"

    /** The pattern an `@Email` of none of its own has. */
    private const val ANY_TEXT = ".*"
}
