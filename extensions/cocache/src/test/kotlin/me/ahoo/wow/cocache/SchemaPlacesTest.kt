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

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import kotlinx.coroutines.runBlocking
import me.ahoo.cocache.core.CoCacheFactory
import me.ahoo.cocache.core.memory.InMemoryBackend
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.KeepMaskStrategy
import me.ahoo.wow.api.query.annotation.Mask
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.cocache.api.StateKey
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Schemas
import me.ahoo.wow.query.mask.PayloadMasks
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.state.PublishedState
import me.ahoo.wow.spi.state.StateEventRecord
import me.ahoo.wow.test.query.MemoryQueries
import org.junit.jupiter.api.Test

/**
 * The Manifest's schema of a state gives the sensitivity fingerprint its class gives, however the schema holds what the
 * class names: in place, by a reference, in a list or a map, or as an alternative. A state view's sink writes what its
 * own schema and the record's class agree on, and evicts what they do not.
 */
class SchemaPlacesTest {
    @JvmInline
    @Sensitive(SensitivityLevel.DISPLAY, mask = Mask(keepPrefix = 3, keepSuffix = 4))
    value class Phone(val value: String)

    data class Plain(val name: String, val phone: String, val secret: String)

    data class Customer(
        val name: String,
        val phone: Phone,
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String,
    )

    data class DisplayedSecret(
        val name: String,
        val phone: Phone,
        @field:Sensitive(SensitivityLevel.DISPLAY) val secret: String,
    )

    data class Card(
        @field:Sensitive(SensitivityLevel.DISPLAY, mask = Mask(strategy = KeepMaskStrategy::class)) val number: String,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(ByCard::class, name = "card"), JsonSubTypes.Type(InCash::class, name = "cash"))
    sealed interface Payment

    data class ByCard(val card: Card) : Payment

    data class InCash(val amount: Int) : Payment

    class Everything(
        val phones: List<Phone>,
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val codes: Map<String, String>,
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val note: String?,
        val cards: Map<String, Card>,
        val payment: Payment,
        val children: List<Everything>,
    ) {
        @field:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        var pin: String = ""
    }

    private fun ref(key: String) = mapOf("\$ref" to "#/\$defs/$key")

    private fun objectOf(vararg properties: Pair<String, Any?>) =
        mapOf("type" to "object", "properties" to mapOf(*properties))

    private val string = mapOf("type" to "string")
    private val phone = string +
        mapOf("x-wow-sensitive" to mapOf("level" to "display"), "x-wow-mask" to mapOf("keepPrefix" to 3, "keepSuffix" to 4))
    private val confidential = mapOf("x-wow-sensitive" to mapOf("level" to "confidential"))
    private val whole = mapOf("x-wow-mask" to mapOf("keepPrefix" to 0, "keepSuffix" to 0))
    private val card = objectOf(
        "number" to string + mapOf(
            "x-wow-sensitive" to mapOf("level" to "display"),
            "x-wow-mask" to mapOf("strategy" to KeepMaskStrategy::class.java.name),
        ),
    )

    private fun fingerprintOf(state: Map<String, Any?>, vararg defs: Pair<String, Any?>): String =
        checkNotNull(SchemaPlaces.fingerprintOf(Schemas(mapOf(*defs, "State" to state)), Manifest.schemaRef("State")))

    @Test
    fun `a state without a sensitive value has one fingerprint, by its class and by its schema`() {
        fingerprintOf(objectOf("name" to string, "phone" to string, "secret" to string)).assert()
            .isEqualTo(StateJson.sensitivityFingerprint(Plain::class.java))
        fingerprintOf(mapOf("type" to "object")).assert()
            .isEqualTo(StateJson.sensitivityFingerprint(Plain::class.java))
        SchemaPlaces.fingerprintOf(Schemas(emptyMap()), Manifest.schemaRef("State")).assert().isNull()
    }

    @Test
    fun `a value type behind a reference, or in place, gives what its class gives, a mask left out being whole`() {
        val expected = StateJson.sensitivityFingerprint(Customer::class.java)
        customerManifest().let { manifest ->
            SchemaPlaces.fingerprintOf(
                Schemas(manifest.defs),
                manifest.contexts.single().aggregates.single().state.schema
            )
        }.assert().isEqualTo(expected)
        fingerprintOf(objectOf("name" to string, "phone" to phone, "secret" to string + confidential + whole)).assert()
            .isEqualTo(expected)
        fingerprintOf(objectOf("name" to string, "phone" to string, "secret" to string + confidential)).assert()
            .isNotEqualTo(expected)
        fingerprintOf(
            objectOf("phone" to phone, "secret" to string + confidential + ("x-wow-mask" to mapOf("redact" to true)))
        )
            .assert().isNotEqualTo(expected)
    }

    @Test
    fun `lists, maps, null, alternatives, what is left out and a type that holds itself give what the class gives`() {
        val state = objectOf(
            "phones" to mapOf("type" to "array", "items" to ref("Phone")),
            "codes" to mapOf("type" to "object", "additionalProperties" to string) + confidential + whole,
            "note" to mapOf("anyOf" to listOf(string, mapOf("type" to "null"))) + confidential + whole,
            "cards" to mapOf("type" to "object", "additionalProperties" to ref("Card")),
            "payment" to mapOf(
                "oneOf" to listOf(
                    mapOf("allOf" to listOf(objectOf("card" to ref("Card")), objectOf("type" to mapOf("const" to "card")))),
                    objectOf("amount" to mapOf("type" to "integer"), "type" to mapOf("const" to "cash")),
                ),
            ),
            "children" to mapOf("type" to "array", "items" to ref("State")),
            "pin" to string + ("writeOnly" to true),
        )
        val expected = StateJson.sensitivityFingerprint(Everything::class.java)
        fingerprintOf(state, "Phone" to phone, "Card" to card).assert().isEqualTo(expected)
        // The same state, its card held in place wherever it stands, and its children one level further by a copy.
        val copy = objectOf("children" to mapOf("type" to "array", "items" to ref("Copy"))).let { own ->
            val properties = (state["properties"] as Map<*, *>) + (own["properties"] as Map<*, *>)
            mapOf("type" to "object", "properties" to properties)
        }
        fingerprintOf(copy, "Copy" to state, "Phone" to phone, "Card" to card).assert().isEqualTo(expected)
    }

    private fun recordOf(version: Int, phone: String, state: Class<*>?): StateEventRecord = StateEventRecord.of(
        ref = CUSTOMER.ref("t", "c-1"),
        version = version,
        commandId = "c-$version",
        requestId = "r-$version",
        commandType = "shop.customer.Change",
        commitTime = 0,
        events = emptyList(),
        state = PublishedState.of(
            version,
            "f",
            WowJson.mapper.readTree("""{"name":"Ann","phone":"$phone","secret":"s3cr3t"}"""),
            state?.let { StateJson.sensitivityFingerprint(it) },
        ),
        appendId = "append-$version",
    )

    @Test
    fun `a value made sensitive, no longer so or at another level evicts its state, and a side that tells none does not`():
        Unit = runBlocking {
        val masks = PayloadMasks(customerManifest())
        val owner = MemoryQueries(customerManifest(), mapOf(CUSTOMER to CustomerView::class.java))
            .snapshot(CUSTOMER, "c-1", CustomerView("Ann", "00000000000", "owner"), tenantId = "t")
        val written = "138****5671"
        val loaded = "000****0000"
        listOf(
            Triple(Customer::class.java, Customer::class.java, written),
            Triple(Plain::class.java, Customer::class.java, loaded),
            Triple(Customer::class.java, Plain::class.java, loaded),
            Triple(Customer::class.java, DisplayedSecret::class.java, loaded),
            Triple(Customer::class.java, null, written),
            Triple(null, Customer::class.java, written),
        ).forEach { (own, record, phone) ->
            runtimeOn(InMemoryBackend()).use { runtime ->
                val caches = StateViewCaches(CoCacheFactory(runtime)) { owner }
                WowCoCacheAutoConfiguration.sinkOf(
                    CUSTOMER,
                    CustomerView::class.java,
                    HOUR,
                    caches,
                    masks,
                    EPOCH_CLOCK,
                    "f",
                    own?.let { StateJson.sensitivityFingerprint(it) },
                ).write(listOf(recordOf(1, "13812345671", record)))
                caches.of<CustomerView>().get(StateKey("t", "c-1"))!!.phone.assert()
                    .describedAs("a sink of $own given a record of $record").isEqualTo(phone)
            }
        }
    }
}
