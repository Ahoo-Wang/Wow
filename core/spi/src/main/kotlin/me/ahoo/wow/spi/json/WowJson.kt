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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.spi.log.TransportCodec
import me.ahoo.wow.spi.state.StateEventJson
import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.json.JsonFactory
import tools.jackson.core.util.BufferRecycler
import tools.jackson.core.util.JsonRecyclerPools
import tools.jackson.core.util.RecyclerPool
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.ValueSerializer
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinFeature
import tools.jackson.module.kotlin.KotlinModule
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * The one JSON mapper configuration of Wow: the kernel's event codec, the cluster codec and every
 * backend build their mappers from [builder], so a value means the same thing wherever it is read.
 *
 * - It registers a fixed set of modules, the Kotlin module and Wow's own, and never discovers others on the class path:
 * what Wow stores and sends must not depend on what a host happens to bring.
 * - Wow's own enumerations are written by their lower-kebab wire names, and read by them alone
 *   ([WowEnums]); a domain's enumerations are written as its Jackson writes them. A `java.time.Month` is written by
 *   its name, as every enumeration is ([MonthNames]). A number for an enumeration is refused ([StrictReads]), where
 *   Jackson would read it, or its text, as the constant of that index.
 * - A `@JvmInline value class` is written and read as the value it holds, by the type that value is declared as, with
 *   the type id of a polymorphic one and the type arguments of a container ([ValueClasses]).
 * - A `kotlin.time.Duration` is ISO-8601 text, as a `java.time.Duration` is ([KotlinDurations]).
 * - An `OffsetDateTime` or a `ZonedDateTime` is read back at the offset it was written with, as a `java.time` value
 *   prints it: `2026-01-02T03:04:05+08:00` reads as `+08:00`, not as the same instant at UTC, which is Jackson's
 *   default. So a state that holds the offset of its event is the state its log rebuilds. A `ZonedDateTime` is
 *   written with its offset, not its region's name, and reads back in that fixed offset.
 * - A read refuses what Wow never writes and Jackson would coerce or read loosely ([StrictReads]): a float or a
 *   string for an integer, a number for a boolean or a `String`, a string for a number, a time on a `LocalDate`. The
 *   numbers and arrays its JSON wrote for dates and times before 9.0 still read.
 * - A [me.ahoo.wow.spi.log.Transport] is written in its one form ([TransportCodec]), wherever a
 *   message embeds one.
 * - JSON numbers keep their exact value. A decimal read into an untyped value (`Any`, `Map<String, Any?>`) or a tree
 *   is a [java.math.BigDecimal] with all its digits and its scale, never a `Double`, so `2.50` stays `2.50`; trees keep
 *   trailing zeros. A negative scale alone is not kept: `1E+3` is written and read as `1000` ([WholeDecimals]), but in
 *   a query's operand ([me.ahoo.wow.spi.json.query.QueryProtocolJson]). An integer is an `Int`, a `Long` or, beyond
 *   `Long`, a [java.math.BigInteger], whichever holds it, which is exact already, and so is, untyped, a number an
 *   exponent leaves with no digit after its point (`1.5e1` is `15`). Typed properties (`Double`, `BigDecimal`, ...) are
 *   read as their type says. Stored and internal JSON reads accept numbers up to the widest stored exact decimal
 *   (131,072 digits before the point and 16,383 after it); external request bodies stay bound by Jackson's default
 *   1,000-digit limit ([JsonReadFailures.requestReader]).
 *
 * - An [AggregateRef] is written as `{type: {context, name}, tenantId, id}`, its derived [AggregateRef.isAssigned]
 *   left out, and an id not chosen yet ([AggregateRef.UNASSIGNED]) written `null`: `(none)` is never an id on the wire,
 *   and a ref that names it is refused when read. A ref whose `id` is null or left out reads as not assigned.
 * - A read ignores the properties it does not know, at every level, as Jackson 3 does by default; stated here so that
 *   the cluster codec's lenient reading and the event codec's reading of older payloads do not rest on
 *   a library default. A request's body is read stricter ([JsonReadFailures.requestReader]): a property given twice
 *   is refused, and a command's body refuses a property its command does not have.
 * - A property with no setter that the class holds in a field, a `val` of its body, is read into that field, as 9.x's
 *   JSON read it: a collection or map it fills as it goes (`val items = sortedSetOf<String>()`, a `MutableList` or
 *   `MutableMap` `val`) reads back filled, and a value set at construction (`val label = ""`) reads back as written.
 *   Jackson 3 would leave either as the class built it. A computed property, a getter with no field behind it, is
 *   written and not read.
 *
 * **Adjacent-minor stored-format rules**:
 * - **Additive fields are optional**: any column, BSON field or JSON property added within the same `wow_format` must
 *   allow `null` or omission with a safe default so an older minor ignoring it preserves valid behaviour.
 * - **Never write `null` to a non-null primitive**: [StrictReads] enables `FAIL_ON_NULL_FOR_PRIMITIVES`, so a newer
 *   minor must never persist `null` for a field an older minor declares as a non-null primitive.
 * - **Closed and open enumerations**: closed enumerations (`Recoverable`, `SnapshotFill`, and any closed enum in
 *   [WowEnums]) never gain new stored values within 10.x. Non-lenient stored enumerations without an `UNKNOWN`
 *   fallback (`TimerStatus`, `Misfire`) require a two-minor rollout (readers first, writers in a later minor) so no
 *   running node sees an unrecognized value. Open lenient enumerations (`LedgerRequest`, `CommandResult.Status`,
 *   `Stage`, `FunctionKind`) may gain values only when older minors degrade safely on `UNKNOWN` or preserve the
 *   unrecognized wire name.
 * - **Access attribute scalars are locked**: within the same `wow_format`, stored `access` attributes
 *   ([me.ahoo.wow.spi.access.AccessValues]) allow only `String`, `Long`, `Boolean` and arrays of those scalars—never
 *   floating-point numbers, objects or new value kinds.
 */
object WowJson {
    /**
     * The widest JSON number Wow's internal readers accept: 131,072 digits before the point and 16,383 after it
     * (PostgreSQL `numeric`, the widest exact decimal of Wow's stores), plus sign, decimal point and exponent.
     */
    internal const val MAX_STORED_INTEGER_DIGITS = 131_072
    private const val MAX_STORED_FRACTION_DIGITS = 16_383
    private const val MAX_NUMBER_LENGTH = MAX_STORED_INTEGER_DIGITS + MAX_STORED_FRACTION_DIGITS + 16

    private val STORED_JSON_FACTORY: JsonFactory = JsonFactory.builder()
        .recyclerPool(HybridRecyclerPool)
        .streamReadConstraints(StreamReadConstraints.builder().maxNumberLength(MAX_NUMBER_LENGTH).build())
        .build()

    /** A new builder with Wow's configuration, for a reader or writer that adds settings of its own. */
    fun builder(): JsonMapper.Builder = base().addModule(WowEnums.module(tolerant = false))

    /** Wow's configuration but for its enumerations ([WowEnums]), which a writer and an older reader read apart. */
    private fun base(factory: JsonFactory = STORED_JSON_FACTORY): JsonMapper.Builder = JsonMapper.builder(factory)
        .addModule(KotlinModule.Builder().enable(KotlinFeature.UseJavaDurationConversion).build())
        .addModule(ValueClasses.module)
        .addModule(MonthNames.module)
        .addModule(WholeDecimals.module)
        .addModule(KotlinDurations.module)
        .addMixIn(ScheduleRule::class.java, ScheduleRuleJson::class.java)
        .addMixIn(AggregateRef::class.java, AggregateRefJson::class.java)
        .addModule(TransportCodec.module)
        .addModule(StateEventJson.module)
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
        .disable(DateTimeFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)
        .let(StrictReads::configure)

    /**
     * A copy of [mapper] whose number-length limit is capped at Jackson's default
     * ([StreamReadConstraints.DEFAULT_MAX_NUM_LEN], 1,000 digits) and whose factory wraps parsers in
     * [SafeNumberJsonFactory] for reading untrusted request bodies ([JsonReadFailures.requestReader]), keeping every
     * other constraint, module, mix-in and feature of [mapper].
     */
    internal fun withRequestReadConstraints(mapper: JsonMapper): JsonMapper {
        val factory = mapper.tokenStreamFactory()
        val constraints = factory.streamReadConstraints()
        val capped = constraints.maxNumberLength <= StreamReadConstraints.DEFAULT_MAX_NUM_LEN
        if (capped && factory is SafeNumberJsonFactory) {
            return mapper
        }
        val base = if (capped) {
            factory
        } else {
            factory.rebuild()
                .streamReadConstraints(
                    constraints.rebuild().maxNumberLength(StreamReadConstraints.DEFAULT_MAX_NUM_LEN).build(),
                )
                .build()
        }
        return ConstrainedBuilder(mapper, SafeNumberJsonFactory(base)).build()
    }

    private class ConstrainedBuilder private constructor(
        state: StateImpl,
        factory: JsonFactory,
    ) : JsonMapper.Builder(state) {
        constructor(mapper: JsonMapper, factory: JsonFactory) : this(StateImpl(mapper.rebuild()), factory)

        init {
            _streamFactory = factory
        }
    }

    /** The mapper of Wow's configuration, as [builder] makes it. */
    val mapper: JsonMapper = builder().build()

    /**
     * A new builder of a reader that may be older than the writer of what it reads, Wow's [builder] reading an
     * unknown value of a result's status, a hop's stage or a function's kind as `UNKNOWN` ([WowEnums]): the client of
     * a peer that was upgraded first, or a node of the minor version before its cluster's. A reader of requests keeps
     * refusing an unknown value: it is newer than its client, and taking a typo for a value would change its meaning.
     */
    fun readerBuilder(): JsonMapper.Builder = base().addModule(WowEnums.module(tolerant = true))

    /**
     * [readerBuilder] for what another service, a gateway in its place, or another node of the service (`ClusterCodec`)
     * sends: a number Jackson's fast decimal parser refuses (`1e2147483648`) fails as malformed JSON on every Jackson
     * minor ([SafeNumberJsonFactory], #11152, #11207). It keeps the digits of a stored decimal, which a peer's results
     * and rows may have, where a request's reader takes 1,000.
     */
    @InternalWowApi
    fun peerReaderBuilder(): JsonMapper.Builder =
        base(SafeNumberJsonFactory(STORED_JSON_FACTORY)).addModule(WowEnums.module(tolerant = true))

    /**
     * The mapper of [readerBuilder], for what a node of the minor version before reads from a newer one: a log entry's
     * transport, a topic's envelope, a peer's `Wow-Call`.
     */
    internal val reader: JsonMapper = readerBuilder().build()

    /**
     * How a [ScheduleRule] is written: its kind in `type` (`at`, `after`, `cron`) beside its fields, as
     * the schedule events, the snapshots and the timers store it. The API has no JSON dependency, so the mapping lives
     * here.
     */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonSubTypes(
        JsonSubTypes.Type(value = ScheduleRule.At::class, name = "at"),
        JsonSubTypes.Type(value = ScheduleRule.After::class, name = "after"),
        JsonSubTypes.Type(value = ScheduleRule.Cron::class, name = "cron"),
    )
    private abstract class ScheduleRuleJson

    /** How an [AggregateRef] is written and read ([AggregateRefWriter], [AggregateRefReader]). */
    @JsonSerialize(using = AggregateRefWriter::class)
    @JsonDeserialize(using = AggregateRefReader::class)
    private interface AggregateRefJson

    /** Writes a ref's type, tenant and id, an id not assigned as `null`. */
    private class AggregateRefWriter : ValueSerializer<AggregateRef>() {
        override fun serialize(value: AggregateRef, gen: JsonGenerator, ctxt: SerializationContext) {
            gen.writeStartObject()
            gen.writeName(TYPE)
            gen.writeStartObject()
            gen.writeStringProperty(CONTEXT, value.type.context)
            gen.writeStringProperty(NAME, value.type.name)
            gen.writeEndObject()
            gen.writeStringProperty(TENANT_ID, value.tenantId)
            gen.writeName(ID)
            if (value.isAssigned) gen.writeString(value.id) else gen.writeNull()
            gen.writeEndObject()
        }
    }

    /** Reads a ref; an `id` null or left out is not assigned, and an id of `(none)` is refused. */
    private class AggregateRefReader : ValueDeserializer<AggregateRef>() {
        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): AggregateRef {
            val node = ctxt.readTree(p)
            val type = node.path(TYPE)
            val id = node.path(ID)
            if (id.isString && id.asString() == AggregateRef.UNASSIGNED) {
                throw MismatchedInputException.from(
                    p,
                    AggregateRef::class.java,
                    "An aggregate ref's id is never ${AggregateRef.UNASSIGNED}: one not assigned is null.",
                )
            }
            return try {
                AggregateType(type.text(p, CONTEXT), type.text(p, NAME)).ref(
                    node.text(p, TENANT_ID),
                    if (id.isMissingNode || id.isNull) AggregateRef.UNASSIGNED else node.text(p, ID),
                )
            } catch (invalid: IllegalArgumentException) {
                throw MismatchedInputException.from(p, AggregateRef::class.java, invalid.message)
            }
        }

        private fun JsonNode.text(p: JsonParser, name: String): String =
            path(name).takeIf { it.isString }?.asString()
                ?: throw MismatchedInputException.from(p, AggregateRef::class.java, "An aggregate ref names its $name.")
    }

    private const val TYPE = "type"
    private const val CONTEXT = "context"
    private const val NAME = "name"
    private const val TENANT_ID = "tenantId"
    private const val ID = "id"

    /**
     * Low-contention [BufferRecycler] pool replacing Jackson 3's default single-queue `ConcurrentDequePool`, whose
     * shared CAS becomes a multi-percent CPU hotspot under concurrent platform and virtual threads.
     *
     * Platform threads (Netty event loops, coroutine workers, Kafka producer threads) use Jackson's soft-referenced
     * [JsonRecyclerPools.threadLocalPool] with zero atomic contention and safe re-entrancy. Virtual threads never touch
     * the thread-local (avoiding per-virtual-thread buffer retention) and instead draw from a strictly bounded
     * 64-stripe lock-free array.
     */
    internal object HybridRecyclerPool : RecyclerPool<BufferRecycler> {
        private const val serialVersionUID = 1L
        private const val STRIPES = 64
        private const val STRIPE_SHIFT = 26
        private const val HASH_MIX = -1640531527 // 0x9E3779B9 golden-ratio multiplier

        private val threadLocal: RecyclerPool<BufferRecycler> = JsonRecyclerPools.threadLocalPool()
        private val virtualSlots = AtomicReferenceArray<BufferRecycler>(STRIPES)

        override fun acquireAndLinkPooled(): BufferRecycler {
            if (!Thread.currentThread().isVirtual) {
                return threadLocal.acquireAndLinkPooled()
            }
            val pooled = virtualSlots.getAndSet(stripeIndex(), null) ?: BufferRecycler()
            return pooled.withPool(this)
        }

        override fun acquirePooled(): BufferRecycler {
            if (!Thread.currentThread().isVirtual) {
                return threadLocal.acquirePooled()
            }
            return virtualSlots.getAndSet(stripeIndex(), null) ?: BufferRecycler()
        }

        override fun releasePooled(pooled: BufferRecycler) {
            if (Thread.currentThread().isVirtual) {
                virtualSlots.compareAndSet(stripeIndex(), null, pooled)
            }
        }

        override fun pooledCount(): Int {
            var count = 0
            for (i in 0 until STRIPES) {
                if (virtualSlots.get(i) != null) {
                    count++
                }
            }
            return count
        }

        override fun clear(): Boolean {
            for (i in 0 until STRIPES) {
                virtualSlots.set(i, null)
            }
            return true
        }

        private fun stripeIndex(): Int {
            val id = Thread.currentThread().threadId()
            return ((id xor (id ushr 32)).toInt() * HASH_MIX) ushr STRIPE_SHIFT
        }

        @Suppress("UnusedPrivateMember")
        private fun readResolve(): Any = HybridRecyclerPool
    }
}
