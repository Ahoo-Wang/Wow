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

package me.ahoo.wow.migrate

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.migrate.example.OrderState
import me.ahoo.wow.spi.json.WowJson
import org.bson.Document
import org.bson.types.Decimal128
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.math.BigDecimal

/**
 * #7983: a 9.x number reads as the number it is, never throwing. A `Decimal128` NaN, infinity or negative zero threw
 * out of `Decimal128.bigDecimalValue()` on `main`, outside any instance, so the read of its page stopped the run. Each
 * is read as a BSON double reads (NaN and the infinities as those doubles; `-0.00` as the zero of its scale, `0.00`),
 * and followed to its end through the order's 9.x `order_paid`, whose V10 `OrderPaid.amount` is a `BigDecimal`.
 */
internal class NineXNonFiniteNumbersTest : MigrateDataFixtures() {
    /** A row: the 9.x [stored] amount, the JSON number it reads as, and the text Wow's JSON writes for it. */
    class Row(val stored: Decimal128, val read: (JsonNode) -> Boolean, val written: String) {
        val finite: Boolean get() = !stored.isNaN && !stored.isInfinite

        override fun toString(): String = if (stored == Decimal128.NEGATIVE_NaN) "-NaN" else stored.toString()
    }

    /** The V10 order as a service whose `OrderPaid.amount` is a `Double` reads it. */
    private data class PaidReading(val amount: Double, val paid: Boolean)

    private val readingModel = aggregate<OrderState>(NineXExample.CONTEXT, "order") {
        initial { OrderState(it.id) }
        evolve<PaidReading>(name = "example.order.OrderPaid") { }
    }

    /** The example's order streams as the instance [INSTANCE], read from BSON, its payment's amount [amount]. */
    private fun paying(amount: Decimal128): List<NineXStream> = NineXExample.ORDER_STREAMS.map { name ->
        val document = Document.parse(NineXExample.resource(name))
        document["id"] = "${document.getString("id")}-$INSTANCE"
        document["aggregateId"] = INSTANCE
        if (document.getInteger("version") == PAID_VERSION) {
            document.getList("body", Document::class.java).single().get("body", Document::class.java)["amount"] = amount
        }
        NineXStream.parse(NineXBson.toNode(document))
    }

    private fun paid(row: Row): NineXStream = paying(row.stored).single { it.version == PAID_VERSION }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a 9x Decimal128 reads as the number it is`(row: Row) {
        val amount = paid(row).events.single().body.get("amount")
        row.read(amount).assert().describedAs("$row read as $amount").isTrue()
    }

    @Test
    fun `a negative Decimal128 that is not zero reads as its exact decimal, its scale kept`() {
        listOf("-1.50", "-1.50E+3", "-0.000123", "-1234567890123456789012345678.901234", "-1E-6176", "-9.999E+6144")
            .map(Decimal128::parse)
            .forEach { value ->
                val read = NineXBson.toNode(Document("n", value)).get("n")
                read.isBigDecimal.assert().describedAs("$value").isTrue()
                read.decimalValue().assert().describedAs("$value").isEqualTo(value.bigDecimalValue())
                read.decimalValue().scale().assert().describedAs("$value").isEqualTo(value.bigDecimalValue().scale())
            }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `a Double field reads it, and a BigDecimal field reads it when finite`(row: Row) {
        val record = StreamConverter(NineXExample.plan).convert(paid(row)).events.single()
        record.body.assert().isEqualTo("""{"amount":${row.written},"paid":true}""")
        val reading = EventCodec().decode(readingModel, record) as PaidReading
        // `-0.00` reads as the decimal zero, so a double reads 0.0, not -0.0.
        // Compared as `Double.compare` does, NaN equal to NaN.
        reading.amount.compareTo(if (row.finite) 0.0 else row.stored.toDouble()).assert().isZero()
        if (row.finite) {
            val paid = EventCodec().decode(NineXExample.orderModel, record)
            paid.toString().assert().contains("amount=0.00")
        } else {
            assertThrows<RuntimeException> { EventCodec().decode(NineXExample.orderModel, record) }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `check --decode names an event a BigDecimal field refuses, and passes one it reads`(row: Row) {
        paying(row.stored).forEach(source::add)
        val exit = run("check", "--config", config().toString(), "--decode")
        if (row.finite) {
            exit.assert().describedAs(printed).isEqualTo(MigrateData.OK)
        } else {
            exit.assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
            printed.assert().contains("order_paid", INSTANCE, "example.order.OrderPaid revision 1")
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `import copies it, and snapshot fails the instance a BigDecimal refuses it in, not the run`(row: Row): Unit =
        runBlocking {
            paying(row.stored).forEach(source::add)
            val config = config().toString()
            run("import", "--config", config).assert().describedAs(printed).isEqualTo(MigrateData.OK)
            output.reset()
            val exit = run("snapshot", "--config", config)
            val ref = NineXExample.orderModel.type.ref("(0)", INSTANCE)
            if (row.finite) {
                exit.assert().describedAs(printed).isEqualTo(MigrateData.OK)
                WowJson.mapper.readTree(store.load(ref)!!.state).get("paidAmount").decimalValue()
                    .assert().isEqualTo(BigDecimal("0.00"))
            } else {
                exit.assert().describedAs(printed).isEqualTo(MigrateData.FAILED)
                printed.assert()
                    .contains("FAILED example.order/(0)/$INSTANCE", "example.order.OrderPaid@1 does not read")
                    .contains("FAILED 1 instances of [example-service.order] have no V10 snapshot")
                store.load(ref).assert().isNull()
                val other = NineXExample.snapshot("order-snapshot.json").aggregateId
                store.load(NineXExample.orderModel.type.ref(other.tenantId, other.id)).assert().isNotNull()
            }
        }

    companion object {
        private const val INSTANCE = "order-non-finite"
        private const val PAID_VERSION = 3

        @JvmStatic
        fun rows(): List<Arguments> = listOf(
            Row(Decimal128.NaN, { it.isDouble && it.doubleValue().isNaN() }, "\"NaN\""),
            Row(Decimal128.NEGATIVE_NaN, { it.isDouble && it.doubleValue().isNaN() }, "\"NaN\""),
            Row(
                Decimal128.POSITIVE_INFINITY,
                { it.isDouble && it.doubleValue() == Double.POSITIVE_INFINITY },
                "\"Infinity\"",
            ),
            Row(
                Decimal128.NEGATIVE_INFINITY,
                { it.isDouble && it.doubleValue() == Double.NEGATIVE_INFINITY },
                "\"-Infinity\"",
            ),
            Row(Decimal128.parse("-0.00"), { it.isBigDecimal && it.decimalValue() == BigDecimal("0.00") }, "0.00"),
        ).map { Arguments.of(it) }
    }
}
