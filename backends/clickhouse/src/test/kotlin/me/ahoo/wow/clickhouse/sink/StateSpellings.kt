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

package me.ahoo.wow.clickhouse.sink

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest

/** The spellings one state has in `$defs`: the same properties, their types and their object written another way. */
object StateSpellings {
    val WALLET = AggregateType("shop", "wallet")

    /** A Manifest of [WALLET], its state's definition [state] beside [defs]. */
    fun manifestOf(
        state: Map<String, Any?>,
        defs: Map<String, Any?> = emptyMap(),
        access: List<AccessAttributeManifest> = emptyList(),
    ) = Manifest(
        contexts = listOf(
            ContextManifest(
                WALLET.context,
                aggregates = listOf(
                    AggregateManifest(
                        WALLET.name,
                        state = StateManifest(Manifest.schemaRef("Wallet")),
                        access = access
                    ),
                ),
            ),
        ),
        defs = defs + ("Wallet" to state),
    )

    /** A state of [properties], each written in place. */
    fun inline(properties: Map<String, Any?>): Manifest = manifestOf(objectOf(properties))

    /** Each spelling of the state [inline] gives of the same properties, by what it does. */
    fun of(properties: Map<String, Any?>): Map<String, Manifest> {
        val references = properties.keys.associateWith { Manifest.refSchema("$it.Type") }
        val definitions = properties.mapKeys { "${it.key}.Type" }
        return linkedMapOf(
            "each type referred to" to manifestOf(objectOf(references), definitions),
            "each type referred to twice removed" to manifestOf(
                objectOf(references),
                properties.keys.associate { "$it.Type" to Manifest.refSchema("$it.Of") } +
                    properties.mapKeys { "${it.key}.Of" },
            ),
            "each type a part beside a word" to manifestOf(
                objectOf(references.mapValues { mapOf("description" to "said here", "allOf" to listOf(it.value)) }),
                definitions,
            ),
            "the properties in a part" to manifestOf(objectOf(emptyMap()) + ("allOf" to listOf(objectOf(properties)))),
            "the properties in a part referred to, their types too" to manifestOf(
                mapOf("allOf" to listOf(Manifest.refSchema("Base"))),
                definitions + ("Base" to objectOf(references)),
            ),
            "the properties beside a reference to the class" to manifestOf(
                Manifest.refSchema("Base") + objectOf(emptyMap()),
                mapOf("Base" to objectOf(properties)),
            ),
        )
    }

    /** A value of the definition [key] or null, as a nullable reference to it is written. */
    fun nullableReference(key: String): Map<String, Any?> = Manifest.nullableSchema(Manifest.refSchema(key))

    fun objectOf(properties: Map<String, Any?>): Map<String, Any?> = mapOf(
        "type" to "object",
        "properties" to properties
    )
}
