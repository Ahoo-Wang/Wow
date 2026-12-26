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

import me.ahoo.wow.api.query.annotation.QueryDecimal
import me.ahoo.wow.api.query.annotation.QueryDuration
import me.ahoo.wow.api.query.annotation.QueryMoney
import me.ahoo.wow.api.query.annotation.QueryReference
import me.ahoo.wow.api.query.annotation.QueryTemporal
import tools.jackson.databind.node.ObjectNode
import java.time.format.DateTimeFormatter
import java.util.Currency
import java.util.concurrent.TimeUnit

/** The keyword of a property's semantic type, and the rules its parameters hold ([QueryKeywords]). */
internal object SemanticTypes {
    /** The largest scale a decimal or money field may declare, matching `NumericFormat.MAX_SCALE`. */
    private const val MAX_SCALE = 34

    /** The sentinel default of `@QueryMoney.scale` meaning "take the fixed currency's standard fraction digits". */
    private const val DEFAULT_MONEY_SCALE = -1

    private val PROPERTY_NAME = Regex("^@?[A-Za-z_][A-Za-z0-9_-]*$")
    private val AGGREGATE_NAME = Regex("^[A-Za-z0-9_][A-Za-z0-9_.-]*$")

    val TYPES: List<Class<out Annotation>> = listOf(
        QueryTemporal::class.java,
        QueryDecimal::class.java,
        QueryMoney::class.java,
        QueryDuration::class.java,
        QueryReference::class.java,
    )

    /** The keyword of the semantic type [annotations] declare for the property [field], which has at most one. */
    fun write(attributes: ObjectNode, annotations: List<Annotation>, field: String) {
        val declared = annotations.filter { annotation -> TYPES.any { it.isInstance(annotation) } }
        check(declared.size <= 1) {
            "A field has one semantic type: $field declares " +
                "${declared.joinToString(" and ") { "@${it.annotationClass.java.simpleName}" }}."
        }
        when (val annotation = declared.singleOrNull() ?: return) {
            is QueryTemporal -> writeTemporal(attributes, annotation, field)
            is QueryDecimal -> {
                requireScale("@QueryDecimal", field, annotation.scale)
                attributes.putObject(QueryKeywords.DECIMAL_KEYWORD).put("scale", annotation.scale)
            }
            is QueryMoney -> writeMoney(attributes, annotation, field)
            is QueryDuration -> {
                val unit = annotation.unit.name.lowercase()
                attributes.putObject(QueryKeywords.DURATION_KEYWORD).put("unit", unit)
            }
            is QueryReference -> writeReference(attributes, annotation, field)
        }
    }

    private fun writeTemporal(attributes: ObjectNode, annotation: QueryTemporal, field: String) {
        if (annotation.pattern.isEmpty()) {
            attributes.putObject(QueryKeywords.TEMPORAL_KEYWORD).put("unit", annotation.unit.name.lowercase())
            return
        }
        check(annotation.unit == TimeUnit.MILLISECONDS) {
            "@QueryTemporal on $field declares either a unit or a pattern, not both."
        }
        check(annotation.pattern.isNotBlank()) {
            "@QueryTemporal on $field: temporal pattern cannot be blank."
        }
        try {
            DateTimeFormatter.ofPattern(annotation.pattern)
        } catch (invalid: IllegalArgumentException) {
            throw IllegalStateException(
                "@QueryTemporal on $field: invalid pattern [${annotation.pattern}]: ${invalid.message}",
                invalid,
            )
        }
        attributes.putObject(QueryKeywords.TEMPORAL_KEYWORD).put("pattern", annotation.pattern)
    }

    private fun writeMoney(attributes: ObjectNode, annotation: QueryMoney, field: String) {
        val currency = annotation.currency.takeIf { it.isNotEmpty() }
        val currencyField = annotation.currencyField.takeIf { it.isNotEmpty() }
        check((currency == null) != (currencyField == null)) {
            "@QueryMoney on $field names exactly one of currency and currencyField."
        }
        val standardCurrency = currency?.let { standardCurrency(field, it) }
        currencyField?.let {
            check(it.matches(PROPERTY_NAME)) {
                "@QueryMoney on $field: currencyField [$it] must name a sibling property."
            }
        }
        val explicitScale = annotation.scale.takeIf { it != DEFAULT_MONEY_SCALE }
        if (explicitScale == null) {
            check(standardCurrency != null) {
                "@QueryMoney on $field with a currencyField must declare its scale."
            }
            check(standardCurrency.defaultFractionDigits >= 0) {
                "@QueryMoney on $field: currency [$currency] has no standard scale; declare one."
            }
        } else {
            requireScale("@QueryMoney", field, explicitScale)
        }
        attributes.putObject(QueryKeywords.MONEY_KEYWORD).apply {
            currency?.let { put("currency", it) }
            currencyField?.let { put("currencyField", it) }
            explicitScale?.let { put("scale", it) }
        }
    }

    private fun writeReference(attributes: ObjectNode, annotation: QueryReference, field: String) {
        check(annotation.aggregate.matches(AGGREGATE_NAME)) {
            "@QueryReference on $field: aggregate name [${annotation.aggregate}] is invalid."
        }
        val context = annotation.context.takeIf { it.isNotEmpty() }
        context?.let {
            check(it.matches(AGGREGATE_NAME)) {
                "@QueryReference on $field: context name [$it] is invalid."
            }
        }
        attributes.putObject(QueryKeywords.REFERENCE_KEYWORD).apply {
            put("aggregate", annotation.aggregate)
            context?.let { put("context", it) }
        }
    }

    private fun requireScale(annotation: String, field: String, scale: Int) {
        check(scale in 0..MAX_SCALE) {
            "$annotation on $field: numeric scale must be within [0, $MAX_SCALE], but was [$scale]."
        }
    }

    private fun standardCurrency(field: String, code: String): Currency {
        val currency = try {
            Currency.getInstance(code)
        } catch (invalid: IllegalArgumentException) {
            throw IllegalStateException("@QueryMoney on $field: currency [$code] is not an ISO 4217 code.", invalid)
        }
        check(currency.currencyCode == code) {
            "@QueryMoney on $field: currency [$code] is not an ISO 4217 code."
        }
        return currency
    }
}
