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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonUnwrapped
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test

/**
 * Platform generic wrappers (`kotlin.Pair`, `kotlin.Triple`, …) whose type arguments name a domain type Wow's JSON
 * leaves out (such as `@JsonIgnoreType`) are checked by [UnwrittenReads] rather than skipped as platform classes
 * (#9404).
 */
class PlatformWrapperUnwrittenReadsTest {
    @JsonIgnoreType
    data class SecretTag(val value: String = "s")

    data class PlainTag(val value: String = "p")

    class PairIgnoredTypeState(val id: String = "i") {
        var pair: Pair<SecretTag, String> = SecretTag() to "s"
    }

    class NullablePairIgnoredTypeState(val id: String = "i") {
        var pair: Pair<SecretTag?, String> = SecretTag() to "s"
    }

    class BothIgnoredPairState(val id: String = "i") {
        var pair: Pair<SecretTag, SecretTag> = SecretTag() to SecretTag()
    }

    class TripleIgnoredTypeState(val id: String = "i") {
        var triple: Triple<String, Int, SecretTag> = Triple("a", 1, SecretTag())
    }

    class NestedPairIgnoredTypeState(val id: String = "i") {
        var pair: Pair<Pair<SecretTag, String>, Int> = (SecretTag() to "s") to 1
    }

    class UnwrappedPairIgnoredTypeState(val id: String = "i") {
        @JsonUnwrapped
        var pair: Pair<SecretTag, String> = SecretTag() to "s"
    }

    class UnwrappedBothIgnoredPairState(val id: String = "i") {
        @JsonUnwrapped
        var pair: Pair<SecretTag, SecretTag> = SecretTag() to SecretTag()
    }

    data class PairIgnoredEvent(val id: String = "i", val pair: Pair<SecretTag, String> = SecretTag() to "s")

    class PlainPlatformPairState(val id: String = "i") {
        var pair: Pair<String, Int> = "a" to 1
        var primitiveArrayPair: Pair<IntArray, String> = intArrayOf(1, 2) to "b"
        var domainPair: Pair<PlainTag, String> = PlainTag() to "c"
        var domainArrayPair: Pair<Array<PlainTag>, String> = arrayOf(PlainTag()) to "d"
    }

    private fun completeState(state: Class<*>): Result<Manifest> = runCatching {
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels()).complete(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "shop",
                        aggregates = listOf(AggregateManifest("plan", state = StateManifest(schemaRef(state.name)))),
                    ),
                ),
            ),
        )
    }

    private fun completeEvent(event: Class<*>): Result<Manifest> = runCatching {
        SchemaIntrospector(javaClass.classLoader, emptyMap(), WrittenModels()).complete(
            Manifest(
                contexts = listOf(
                    ContextManifest(
                        "shop",
                        aggregates = listOf(
                            AggregateManifest(
                                "plan",
                                state = StateManifest(schemaRef(PlainPlatformPairState::class.java.name)),
                                events = listOf(EventManifest("PairIgnored", schema = schemaRef(event.name))),
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `a Pair of an ignored type is refused since its snapshot cannot be read (#9404)`() {
        val json = StateJson.mapper.writeValueAsString(PairIgnoredTypeState())
        json.assert().isEqualTo("""{"id":"i","pair":{"second":"s"}}""")
        runCatching { StateJson.mapper.readValue(json, PairIgnoredTypeState::class.java) }
            .exceptionOrNull().assert().isNotNull()

        val refusal = completeState(PairIgnoredTypeState::class.java).exceptionOrNull()
        refusal.assert().isNotNull()
        refusal!!.message.assert().contains("pair.first").contains("kotlin.Pair")
    }

    @Test
    fun `nullable, double-ignored, Triple, nested, unwrapped, and event Pair wrappers of ignored types are refused (#9404)`() {
        val nullableRefusal = completeState(NullablePairIgnoredTypeState::class.java).exceptionOrNull()
        nullableRefusal.assert().isNotNull()
        nullableRefusal!!.message.assert().contains("pair.first")

        val bothRefusal = completeState(BothIgnoredPairState::class.java).exceptionOrNull()
        bothRefusal.assert().isNotNull()
        bothRefusal!!.message.assert().contains("pair.first").contains("pair.second")

        val tripleRefusal = completeState(TripleIgnoredTypeState::class.java).exceptionOrNull()
        tripleRefusal.assert().isNotNull()
        tripleRefusal!!.message.assert().contains("triple.third").contains("kotlin.Triple")

        val nestedRefusal = completeState(NestedPairIgnoredTypeState::class.java).exceptionOrNull()
        nestedRefusal.assert().isNotNull()
        nestedRefusal!!.message.assert().contains("pair.first")

        val unwrappedRefusal = completeState(UnwrappedPairIgnoredTypeState::class.java).exceptionOrNull()
        unwrappedRefusal.assert().isNotNull()
        unwrappedRefusal!!.message.assert().contains("first").contains("kotlin.Pair")

        val unwrappedBothRefusal = completeState(UnwrappedBothIgnoredPairState::class.java).exceptionOrNull()
        unwrappedBothRefusal.assert().isNotNull()
        unwrappedBothRefusal!!.message.assert().contains("first").contains("second")

        val eventRefusal = completeEvent(PairIgnoredEvent::class.java).exceptionOrNull()
        eventRefusal.assert().isNotNull()
        eventRefusal!!.message.assert().contains("pair.first").contains("kotlin.Pair")
    }

    @Test
    fun `platform pairs of plain, primitive-array, and non-ignored domain types build cleanly (#9404)`() {
        completeState(PlainPlatformPairState::class.java).exceptionOrNull().assert().isNull()
        val json = StateJson.mapper.writeValueAsString(PlainPlatformPairState())
        val back = StateJson.mapper.readValue(json, PlainPlatformPairState::class.java)
        back.pair.assert().isEqualTo("a" to 1)
        back.domainPair.assert().isEqualTo(PlainTag() to "c")
    }
}
