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

package me.ahoo.wow.cocache

import me.ahoo.wow.manifest.Additional
import me.ahoo.wow.manifest.Schema
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.WowMask
import me.ahoo.wow.spi.json.StateSensitivity

/**
 * The places of a state's JSON as the Manifest's schema of it tells them, with what it marks `x-wow-sensitive`,
 * `x-wow-mask` and `writeOnly`: the same paths and rules as the state's class gives, so both have one sensitivity
 * fingerprint ([StateSensitivity]).
 */
internal object SchemaPlaces {
    /**
     * The sensitivity fingerprint of the state whose schema [ref] names among [schemas]
     * ([me.ahoo.wow.spi.json.StateJson.sensitivityFingerprint] of its class); null when they hold no such schema.
     */
    fun fingerprintOf(schemas: Schemas, ref: String): String? =
        schemas.at(ref)?.let { StateSensitivity.fingerprintOf(SchemaPlace(it, isProperty = false)) }

    /** The value [schema] describes; [isProperty] when it is a property's, which alone may be left out of a read. */
    private class SchemaPlace(private val schema: Schema, private val isProperty: Boolean) : StateSensitivity.Place {
        override val rule: String? get() = schema.wow.sensitive?.let { ruleOf(it.level, schema.wow.mask) }

        override val isLeftOut: Boolean get() = isProperty && SensitiveSchemas.writeOnly(schema)

        /** What it refers to, each of its parts, and each alternative but `null`, which is no value to mask. */
        override val alike: List<StateSensitivity.Place>
            get() = (listOfNotNull(schema.target) + schema.parts + schema.alternatives.filterNot { it.isNullAlternative })
                .map { SchemaPlace(it, isProperty = false) }

        override val held: List<Pair<String, StateSensitivity.Place>>
            get() = buildList {
                schema.properties.forEach { (name, property) ->
                    add(StateSensitivity.property(name) to SchemaPlace(property, isProperty = true))
                }
                (listOfNotNull(schema.items) + schema.prefixItems).forEach {
                    add(StateSensitivity.ITEMS to SchemaPlace(it, isProperty = false))
                }
                (schema.additional as? Additional.Of)?.let {
                    add(StateSensitivity.VALUES to SchemaPlace(it.schema, isProperty = false))
                }
            }

        // By the node of the Manifest it reads, not by what the node holds: a definition met again is the same place.
        override fun equals(other: Any?): Boolean =
            other is SchemaPlace && schema.tree === other.schema.tree && isProperty == other.isProperty

        override fun hashCode(): Int = 31 * System.identityHashCode(schema.tree) + isProperty.hashCode()
    }

    /** The rule of a value at [level] masked by [mask]; one the schema gives no mask is masked whole. */
    private fun ruleOf(level: String, mask: WowMask?): String = when (mask) {
        null -> StateSensitivity.ruleOf(level)
        is WowMask.Keep -> StateSensitivity.ruleOf(level, mask.keepPrefix, mask.keepSuffix)
        is WowMask.Strategy -> StateSensitivity.ruleOf(level, strategy = mask.name)
        WowMask.Redact -> StateSensitivity.redacted(level)
    }
}
