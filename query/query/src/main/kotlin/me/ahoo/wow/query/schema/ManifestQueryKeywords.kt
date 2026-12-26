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

package me.ahoo.wow.query.schema

import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.manifest.Schema
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.WowMask
import me.ahoo.wow.manifest.WowTemporal
import me.ahoo.wow.spi.json.query.EventStreamFields
import me.ahoo.wow.spi.json.query.SnapshotFields

/**
 * The `x-wow-*` keywords of a Manifest property schema (#4332, `QueryKeywords` of `manifest-tools`), each the 1:1
 * image of a `:query-api` annotation and of the 9.x schema declaration it stands for:
 *
 * | Keyword | Declaration |
 * | --- | --- |
 * | `x-wow-sensitive` `{level}` | [MaskRule.level] |
 * | `x-wow-mask` `{keepPrefix, keepSuffix}` / `{strategy}` | [MaskRule.mask] ([QueryMask.Keep] / [QueryMask.Strategy]) |
 * | `x-wow-alias` `[path, ...]` | [QueryFieldDeclaration.aliases] |
 * | `x-wow-temporal` `{unit}` / `{pattern}` | [Temporal.Epoch] / [Temporal.Formatted] |
 * | `x-wow-decimal` `{scale}` | [NumericFormat.Decimal] |
 * | `x-wow-money` `{currency \| currencyField, scale?}` | [NumericFormat.Money.of] |
 * | `x-wow-duration` `{unit}` | [TimeSpan] |
 * | `x-wow-reference` `{aggregate, context?}` | [Reference] (the declaring context when omitted) |
 * | `x-wow-text` `{}` | [QueryFieldDeclaration.text], on each string leaf (an array's items, a union's strings) |
 * | `x-wow-index` (state root) | informational: the storage's index DDL reads it, the query schema does not |
 */
internal object ManifestQueryKeywords {
    const val SENSITIVE: String = SchemaDialect.SENSITIVE
    const val MASK: String = SchemaDialect.MASK
    const val ALIAS: String = SchemaDialect.ALIAS
    const val TEMPORAL: String = SchemaDialect.TEMPORAL
    const val DECIMAL: String = SchemaDialect.DECIMAL
    const val MONEY: String = SchemaDialect.MONEY
    const val DURATION: String = SchemaDialect.DURATION
    const val REFERENCE: String = SchemaDialect.REFERENCE
    const val TEXT: String = SchemaDialect.TEXT
    const val INDEX: String = SchemaDialect.INDEX
}

/**
 * Which query model's facts (`x-wow-alias`, `deprecated`) [ManifestSchemaReader] reads from a schema: [NONE] for a
 * payload's mask; [SNAPSHOT] ignores `events` aliases; [EVENTS] ignores `state` aliases; [ALL] reads every alias.
 */
internal enum class ManifestQueryFacts(val ignoredAliasRoot: String?) {
    NONE(null),
    SNAPSHOT(EventStreamFields.EVENTS),
    EVENTS(SnapshotFields.STATE),
    ALL(null),
}

/** The `x-wow-*` keywords of one typed [Schema], read with messages that name the field. */
internal class ManifestKeywords(private val schema: Schema, private val field: String) {
    fun temporal(): Temporal? = keyword(ManifestQueryKeywords.TEMPORAL)?.let {
        declared(ManifestQueryKeywords.TEMPORAL) {
            when (val temporal = schema.wow.temporal) {
                is WowTemporal.Formatted -> Temporal.Formatted(temporal.pattern)
                is WowTemporal.Epoch -> Temporal.Epoch(timeUnitOf(temporal.unit))
                null -> throw IllegalArgumentException("declares either a unit or a pattern, not both")
            }
        }
    }

    fun decimal(): NumericFormat? = keyword(ManifestQueryKeywords.DECIMAL)?.let {
        declared(ManifestQueryKeywords.DECIMAL) {
            val scale = schema.wow.decimal?.scale ?: throw IllegalArgumentException("scale is required")
            NumericFormat.Decimal(scale)
        }
    }

    fun money(): NumericFormat? = keyword(ManifestQueryKeywords.MONEY)?.let { raw ->
        declared(ManifestQueryKeywords.MONEY) {
            val money = schema.wow.money
            NumericFormat.Money.of(
                currency = money?.currency ?: raw["currency"] as? String,
                currencyField = money?.currencyField ?: raw["currencyField"] as? String,
                scale = money?.scale ?: (raw["scale"] as? Number)?.toInt(),
            )
        }
    }

    fun duration(): TimeSpan? = keyword(ManifestQueryKeywords.DURATION)?.let {
        declared(ManifestQueryKeywords.DURATION) {
            val unit = schema.wow.duration?.unit ?: throw IllegalArgumentException("unit is required")
            TimeSpan(timeUnitOf(unit))
        }
    }

    fun reference(contextName: String): Reference? = keyword(ManifestQueryKeywords.REFERENCE)?.let { raw ->
        declared(ManifestQueryKeywords.REFERENCE) {
            val reference = schema.wow.reference
            Reference(
                contextName = reference?.context ?: raw["context"] as? String ?: contextName,
                aggregateName = reference?.aggregate ?: raw["aggregate"] as String,
                tenantField = reference?.tenantField ?: raw["tenantField"] as? String,
            )
        }
    }

    /** Whether the property is marked `x-wow-text`, an object with nothing in it. */
    fun text(): Boolean = keyword(ManifestQueryKeywords.TEXT) != null && schema.wow.text

    fun aliases(facts: ManifestQueryFacts): Set<QueryField<*>>? {
        if (facts == ManifestQueryFacts.NONE) return null
        return schema[ManifestQueryKeywords.ALIAS]?.let { raw ->
            declared(ManifestQueryKeywords.ALIAS) {
                val list = raw as List<*>
                val typed = schema.wow.aliases
                val names = if (typed.size == list.size) typed else list.map { it as String }
                names.map(::QueryField)
                    .filterTo(linkedSetOf()) { it.path.substringBefore('.') != facts.ignoredAliasRoot }
                    .takeIf { it.isNotEmpty() }
            }
        }
    }

    fun maskRule(strategies: MaskStrategyResolver): MaskRule? {
        val sensitive = keyword(ManifestQueryKeywords.SENSITIVE)
        val mask = keyword(ManifestQueryKeywords.MASK)
        if (sensitive == null) {
            if (mask != null) conflict("${ManifestQueryKeywords.MASK} requires ${ManifestQueryKeywords.SENSITIVE}")
            return null
        }
        val level = declared(ManifestQueryKeywords.SENSITIVE) {
            val name = schema.wow.sensitive?.level ?: sensitive["level"] as String
            requireNotNull(WireNames.entryOf<SensitivityLevel>(name)) {
                "Not a sensitivity level: '$name'; one of ${WireNames.namesOf<SensitivityLevel>().joinToString()}."
            }
        }
        val queryMask = mask?.let { raw ->
            declared(ManifestQueryKeywords.MASK) {
                when (val typed = schema.wow.mask) {
                    is WowMask.Redact -> QueryMask.REDACT
                    is WowMask.Strategy -> QueryMask.Strategy(typed.name)
                    is WowMask.Keep -> QueryMask.Keep(typed.keepPrefix, typed.keepSuffix)
                    null -> QueryMask.ofKeyword(raw)
                }
            }
        } ?: QueryMask.FULL
        return try {
            MaskRule(level, queryMask, strategies)
        } catch (unregistered: QuerySchemaConflictException) {
            // The rule names no property: say on which the strategy is asked.
            throw QuerySchemaConflictException(
                "Invalid ${ManifestQueryKeywords.MASK} on [$field]: ${unregistered.message}",
                unregistered,
            )
        }
    }

    private fun keyword(name: String): Map<*, *>? = schema[name]?.let {
        it as? Map<*, *> ?: conflict("$name must be an object")
    }

    /** The value [read] builds, a malformed keyword failing the schema build with its own message. */
    @Suppress("TooGenericExceptionCaught")
    private inline fun <T> declared(keyword: String, read: () -> T): T = try {
        read()
    } catch (error: RuntimeException) {
        throw QuerySchemaConflictException("Invalid $keyword on [$field]: ${error.message}", error)
    }

    private fun conflict(message: String): Nothing =
        throw QuerySchemaConflictException("Invalid Manifest query keyword on [$field]: $message.")
}
