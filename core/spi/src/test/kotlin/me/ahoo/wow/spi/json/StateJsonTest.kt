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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Misuse
import me.ahoo.wow.api.query.AggregationMetric
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.spi.json.query.QueryProtocolJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.math.BigDecimal
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.stream.Stream

/** The shape of a state's JSON and its fingerprint (finding R5.A-19: the kernel and the Manifest's generator share it). */
class StateJsonTest {
    data class Account(val owner: String, val balance: Long, val tags: Set<Tag>)

    enum class Tag { VIP, FROZEN }

    data class Renamed(val holder: String, val balance: Long, val tags: Set<Tag>)

    data class Money(@get:JsonValue val cents: Long)

    data class Box(val count: Int, val nullableCount: Int?, val label: String)

    data class Recursive(val name: String, val next: Recursive?, val children: List<Recursive>)

    @Test
    fun `a state's shape is its serialized properties, sorted, each described`() {
        StateJson.shape(Account::class.java).assert()
            .isEqualTo("{balance:long,owner:java.lang.String,tags:java.util.Set<enum(FROZEN,VIP)>}")
        // The first 64 bits of the shape's SHA-256, in hex.
        val sha256 = MessageDigest.getInstance("SHA-256").digest(StateJson.shape(Account::class.java).toByteArray())
        StateJson.fingerprint(Account::class.java).assert().hasSize(16)
            .isEqualTo(sha256.joinToString("") { "%02x".format(it) }.take(16))
            .isEqualTo(StateJson.fingerprint(Account::class.java, StateJson.mapper))
        StateJson.fingerprint(Renamed::class.java).assert().isNotEqualTo(StateJson.fingerprint(Account::class.java))
    }

    @Test
    fun `pinned canonical shape of every non-polymorphic node kind`() {
        // Object, primitives vs boxed Int?, platform types.
        StateJson.shape(Box::class.java).assert()
            .isEqualTo("{count:int,label:java.lang.String,nullableCount:java.lang.Integer}")
        // Enum.
        StateJson.shape(Tag::class.java).assert().isEqualTo("enum(FROZEN,VIP)")
        // Container (List, Map).
        data class Holder(val tags: List<Tag>, val scores: Map<String, BigDecimal>, val codes: Array<String>)
        StateJson.shape(Holder::class.java).assert()
            .isEqualTo(
                "{codes:java.lang.String[],scores:java.util.Map<java.lang.String,java.math.BigDecimal>," +
                    "tags:java.util.List<enum(FROZEN,VIP)>}",
            )
        // Platform type without type arguments.
        StateJson.shape(Instant::class.java).assert().isEqualTo("java.time.Instant")
        // Scalar (@JsonValue) keeps its class name.
        StateJson.shape(Money::class.java).assert().isEqualTo(Money::class.java.name)
        // Back-reference (^n).
        StateJson.shape(Recursive::class.java).assert()
            .isEqualTo("{children:java.util.List<^2>,name:java.lang.String,next:^1}")
    }

    @Test
    fun `a state's sets and maps read back in their written order`() {
        val tags = StateJson.mapper.readValue(
            """{"owner":"a","balance":1,"tags":["VIP","FROZEN"]}""",
            Account::class.java
        )
            .tags
        tags.toList().assert().containsExactly(Tag.VIP, Tag.FROZEN)
    }

    class CountingFilter {
        init {
            constructions++
        }

        override fun equals(other: Any?): Boolean {
            invocations++
            return other == "skip"
        }

        override fun hashCode(): Int = 0

        companion object {
            @Volatile
            var constructions: Int = 0

            @Volatile
            var invocations: Int = 0
        }
    }

    class ThrowingFilter {
        init {
            error("CUSTOM filter constructor must never be invoked")
        }
    }

    data class CustomValueFiltered(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CountingFilter::class)
        val label: String = "keep",
    )

    data class CustomThrowingFiltered(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = ThrowingFilter::class)
        val label: String = "keep",
    )

    data class CustomContentFiltered(
        @get:JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = CountingFilter::class)
        val tags: Map<String, String> = mapOf("a" to "keep"),
    )

    @JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CountingFilter::class)
    data class CustomClassFiltered(val label: String = "keep")

    @JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = ThrowingFilter::class)
    class CustomMapSubclass : LinkedHashMap<String, String>()

    @JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = ThrowingFilter::class)
    class CustomListSubclass : ArrayList<String>()

    data class CustomWriteOnlyCommand(
        @param:JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = ThrowingFilter::class)
        val secret: String = "keep",
    )

    class CustomAnyGetterFiltered(private val extra: Map<String, String>) {
        @JsonAnyGetter
        @JsonInclude(content = JsonInclude.Include.CUSTOM, contentFilter = CountingFilter::class)
        fun all(): Map<String, String> = extra
    }

    @JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CountingFilter::class)
    class CustomClassAnyGetterFiltered(private val extra: Map<String, String>) {
        @JsonAnyGetter
        fun all(): Map<String, String> = extra
    }

    @JsonFormat(shape = JsonFormat.Shape.ARRAY)
    data class CustomArrayShapeFiltered(
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CountingFilter::class)
        val label: String = "keep",
    )

    data class CustomUnwrappedHost(
        @get:JsonUnwrapped(prefix = "p_")
        val inner: CustomValueFiltered = CustomValueFiltered("keep"),
    )

    data class PlainInner(val label: String = "keep")

    data class CustomUnwrappedProperty(
        @get:JsonUnwrapped(prefix = "p_")
        @get:JsonInclude(JsonInclude.Include.CUSTOM, valueFilter = CountingFilter::class)
        val inner: PlainInner = PlainInner("keep"),
    )

    @Test
    fun `StateJson mapper fails fast on @JsonInclude(CUSTOM) without constructing or invoking the filter, while QueryProtocolJson keeps AggregationJson working`() {
        CountingFilter.constructions = 0
        CountingFilter.invocations = 0
        val customMap = CustomMapSubclass().apply { put("a", "keep") }
        val customList = CustomListSubclass().apply { add("keep") }
        listOf(
            CustomValueFiltered("keep") to CustomValueFiltered::class.java.name,
            CustomThrowingFiltered("keep") to CustomThrowingFiltered::class.java.name,
            CustomContentFiltered(mapOf("a" to "keep")) to CustomContentFiltered::class.java.name,
            CustomClassFiltered("keep") to CustomClassFiltered::class.java.name,
            customMap to CustomMapSubclass::class.java.name,
            customList to CustomListSubclass::class.java.name,
            CustomAnyGetterFiltered(mapOf("a" to "keep")) to CustomAnyGetterFiltered::class.java.name,
            CustomClassAnyGetterFiltered(mapOf("a" to "keep")) to CustomClassAnyGetterFiltered::class.java.name,
            CustomArrayShapeFiltered("keep") to CustomArrayShapeFiltered::class.java.name,
            CustomUnwrappedHost(CustomValueFiltered("keep")) to CustomValueFiltered::class.java.name,
            CustomUnwrappedProperty(PlainInner("keep")) to CustomUnwrappedProperty::class.java.name,
        ).forEach { (value, ownerName) ->
            val failure = assertThrows<RuntimeException> { StateJson.mapper.writeValueAsString(value) }
            val misuse = StateJson.guardFailure(failure)
            misuse.assert().describedAs(ownerName).isNotNull()
            misuse!!.message.orEmpty().assert().describedAs(ownerName).contains("@JsonInclude(CUSTOM)", ownerName)
        }
        StateJson.guardFailure(Misuse.State("unrelated")).assert().isNull()

        // CommandBodyJson also fails fast on write-only @JsonInclude(CUSTOM) without constructing the filter.
        val bodyFailure = assertThrows<RuntimeException> { CommandBodyJson.text(CustomWriteOnlyCommand("secret")) }
        StateJson.guardFailure(bodyFailure).assert().isNotNull()

        // guardCustomInclusion is idempotent on already-guarded mappers.
        val guardedWow = StateJson.guardCustomInclusion(WowJson.mapper)
        StateJson.guardCustomInclusion(guardedWow).assert().isSameAs(guardedWow)

        // Fail-fast serializer guard must never construct or probe values through the filter.
        CountingFilter.constructions.assert().isEqualTo(0)
        CountingFilter.invocations.assert().isEqualTo(0)

        // Introspection (fingerprint / shape) still works on StateJson.mapper without constructing filters.
        StateJson.fingerprint(CustomThrowingFiltered::class.java).assert().hasSize(16)
        StateJson.fingerprint(CustomMapSubclass::class.java).assert().hasSize(16)

        // Wow's own QueryProtocolJson AggregationJson mixin (@JsonInclude(CUSTOM) MatchAllFilterExclusion) stays intact.
        val countJson = QueryProtocolJson.mapper.writeValueAsString(AggregationMetric.Count("n", MatchAllFilter))
        countJson.assert().doesNotContain("filter")
    }

    @Test
    fun `StateJson guardDomainWriting fails fast on single-pass iterables and streams without draining them`() {
        val domainMapper = StateJson.guardDomainWriting(StateJson.mapper)
        StateJson.guardDomainWriting(domainMapper).assert().isSameAs(domainMapper)
        val drained = AtomicBoolean(false)
        val oneShot = Iterable {
            drained.set(true)
            listOf("a").iterator()
        }
        listOf<Any>(
            oneShot,
            sequenceOf("a", "b"),
            listOf("a").iterator(),
            Stream.of("a"),
        ).forEach { value ->
            val failure = assertThrows<RuntimeException> { domainMapper.writeValueAsString(value) }
            val misuse = StateJson.guardFailure(failure)
            misuse.assert().describedAs(value.javaClass.name).isNotNull()
            misuse!!.message.orEmpty().assert().contains("Single-pass iterable/stream")
        }
        drained.get().assert().isFalse()
    }
}
