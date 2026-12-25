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

import tools.jackson.core.JsonGenerator
import tools.jackson.core.JsonParser
import tools.jackson.databind.BeanDescription
import tools.jackson.databind.DeserializationConfig
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.deser.ValueDeserializerModifier
import tools.jackson.databind.deser.std.DelegatingDeserializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.node.TreeTraversingParser
import tools.jackson.databind.ser.jdk.NumberSerializer
import java.math.BigDecimal
import java.math.BigInteger

/**
 * A decimal of negative scale is the integer it is, written and read (#10418): `1E+3` is written `1000`, and `1e3` reads
 * as a `BigDecimal` of scale 0, or, where nothing says a decimal is meant (`Number`, `Any`), as the integer that `1000`
 * reads as. PostgreSQL's `jsonb` keeps no exponent, so a value kept with one would not be the value read back, and
 * `BigDecimal.equals` tells the two apart. So is, where nothing says a decimal is meant, one an exponent leaves with no
 * digit after its point: `1.5e1`, and a `Double`'s `1.2345678901234568E16`, whose text comes back as an integer's.
 * Every other scale is kept: `1.0` has a digit there, and stays the decimal it is. So does a scale-0 decimal read
 * through a tree parser (`TreeTraversingParser`, such as a store's `DecimalNode` average of `2` or a tree-decoded
 * body): its node says a decimal is meant, where JSON text has its digits alone.
 *
 * An exponent writes many digits in a few characters, so they are counted before they are made: a write refuses more
 * than PostgreSQL's `numeric` holds before the point ([WowJson.MAX_STORED_INTEGER_DIGITS]), and a read more than its
 * reader takes written out (`maxNumberLength`: 1,000 in a request's body, [JsonReadFailures.requestReader]).
 *
 * A tree keeps the exponent it was read with, since its number may be a `Double`'s (`1.0E300`), and so does what a
 * serializer of the domain's own writes. A query's operand keeps its own ([keepAsWritten]): no store keeps it.
 */
internal object WholeDecimals {
    val module: SimpleModule = SimpleModule("wow-whole-decimals")
        .addSerializer(BigDecimal::class.java, Writer)
        .setDeserializerModifier(Reads)

    /**
     * Has [later], a module registered after this one, write and read a decimal as its text has it, no digit made that
     * its exponent stands for. It holds for a type, not for a place: the mapper [later] is registered into reads all
     * its decimals so.
     */
    fun keepAsWritten(later: SimpleModule) {
        later.addSerializer(BigDecimal::class.java, NumberSerializer(BigDecimal::class.java))
        later.setDeserializerModifier(KeepsAsWritten)
    }

    /** Whether [type]'s reader reads decimals: `Number`'s reads those of an untyped value too, as Jackson has it. */
    private fun readsDecimals(type: Class<*>): Boolean = type == BigDecimal::class.java || type == Number::class.java

    /** The digits of [decimal], one of negative scale, written out: a `Long`, as a scale takes the whole of an `Int`. */
    private fun digitsOf(decimal: BigDecimal): Long =
        if (decimal.signum() == 0) 1 else decimal.precision().toLong() - decimal.scale()

    /** Jackson's writer of a decimal, a string-shaped one and the format it describes included. */
    private object Writer : NumberSerializer(BigDecimal::class.java) {
        override fun serialize(value: Number, g: JsonGenerator, ctxt: SerializationContext) {
            val decimal = value as BigDecimal
            if (decimal.scale() >= 0) {
                g.writeNumber(decimal)
                return
            }
            val digits = digitsOf(decimal)
            if (digits > WowJson.MAX_STORED_INTEGER_DIGITS) {
                ctxt.reportMappingProblem(
                    "A decimal of $digits digits before its point: a store holds at most " +
                        "${WowJson.MAX_STORED_INTEGER_DIGITS}.",
                )
            }
            g.writeNumber(decimal.setScale(0))
        }
    }

    private object Reads : ValueDeserializerModifier() {
        override fun modifyDeserializer(
            config: DeserializationConfig,
            beanDesc: BeanDescription.Supplier,
            deserializer: ValueDeserializer<*>,
        ): ValueDeserializer<*> =
            if (readsDecimals(beanDesc.beanClass) && deserializer !is AsWritten) Reader(deserializer) else deserializer
    }

    /** Jackson asks the modifier of the module registered last first, so [Reads] finds the reader this one marked. */
    private object KeepsAsWritten : ValueDeserializerModifier() {
        override fun modifyDeserializer(
            config: DeserializationConfig,
            beanDesc: BeanDescription.Supplier,
            deserializer: ValueDeserializer<*>,
        ): ValueDeserializer<*> = if (readsDecimals(beanDesc.beanClass)) AsWritten(deserializer) else deserializer
    }

    private class AsWritten(delegate: ValueDeserializer<*>) : DelegatingDeserializer(delegate) {
        override fun newDelegatingInstance(newDelegatee: ValueDeserializer<*>): ValueDeserializer<*> =
            AsWritten(newDelegatee)
    }

    private class Reader(delegate: ValueDeserializer<*>) : DelegatingDeserializer(delegate) {
        override fun newDelegatingInstance(newDelegatee: ValueDeserializer<*>): ValueDeserializer<*> =
            Reader(newDelegatee)

        override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Any? {
            val value = super.deserialize(p, ctxt)
            if (value !is BigDecimal || value.scale() > 0) {
                return value
            }
            if (value.scale() < 0) {
                // The mapper's own limit: a tree's parser has none to give.
                ctxt.streamReadConstraints().validateIntegerLength(digitsOf(value).coerceAtMost(MOST_DIGITS).toInt())
            }
            val whole = value.setScale(0)
            val meant = handledType() == BigDecimal::class.java || value.scale() == 0 && p is TreeTraversingParser
            return if (meant) whole else narrowest(whole.unscaledValue())
        }
    }

    /** [integer] as Jackson reads its digits: an `Int`, a `Long` or a `BigInteger`, the first that holds it. */
    private fun narrowest(integer: BigInteger): Number = when {
        integer.bitLength() < Int.SIZE_BITS -> integer.toInt()
        integer.bitLength() < Long.SIZE_BITS -> integer.toLong()
        else -> integer
    }

    private const val MOST_DIGITS = Int.MAX_VALUE.toLong()
}
