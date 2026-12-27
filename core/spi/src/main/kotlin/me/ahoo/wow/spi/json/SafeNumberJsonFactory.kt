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

import tools.jackson.core.JsonParser
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.exc.StreamReadException
import tools.jackson.core.io.IOContext
import tools.jackson.core.json.JsonFactory
import tools.jackson.core.util.JsonParserDelegate
import java.io.DataInput
import java.io.InputStream
import java.io.Reader
import java.math.BigDecimal
import java.math.BigInteger

/**
 * A [JsonFactory] for JSON of others—a request's body, a peer's answer, or an inter-node cluster message
 * (`ClusterCodec`)—that wraps every blocking parser it creates in [SafeNumberParser], turning a raw
 * [NumberFormatException] thrown on Jackson 3.2 when a numeric exponent overflows `Int` (such as `1e2147483648`) into
 * a [StreamReadException] (#11117, #11152, #11207), matching Jackson 3.1's `ParserBase._reportBigDecimalFailure`.
 * Non-blocking feeder parsers are not used for these reads and are left unwrapped.
 */
internal class SafeNumberJsonFactory(base: JsonFactory) : JsonFactory(base) {
    override fun copy(): JsonFactory = SafeNumberJsonFactory(this)

    override fun _createParser(readCtxt: ObjectReadContext, ctxt: IOContext, `in`: InputStream): JsonParser =
        SafeNumberParser(super._createParser(readCtxt, ctxt, `in`))

    override fun _createParser(readCtxt: ObjectReadContext, ctxt: IOContext, r: Reader): JsonParser =
        SafeNumberParser(super._createParser(readCtxt, ctxt, r))

    override fun _createParser(
        readCtxt: ObjectReadContext,
        ctxt: IOContext,
        data: CharArray,
        offset: Int,
        len: Int,
        recyclable: Boolean,
    ): JsonParser = SafeNumberParser(super._createParser(readCtxt, ctxt, data, offset, len, recyclable))

    override fun _createParser(
        readCtxt: ObjectReadContext,
        ctxt: IOContext,
        data: ByteArray,
        offset: Int,
        len: Int,
    ): JsonParser = SafeNumberParser(super._createParser(readCtxt, ctxt, data, offset, len))

    override fun _createParser(readCtxt: ObjectReadContext, ctxt: IOContext, input: DataInput): JsonParser =
        SafeNumberParser(super._createParser(readCtxt, ctxt, input))
}

/**
 * Wraps [JsonParser] number reads so a raw [NumberFormatException] becomes a [StreamReadException] carrying the
 * delegate parser's location without echoing client input (#11117).
 */
internal class SafeNumberParser(delegate: JsonParser) : JsonParserDelegate(delegate) {
    override fun getDecimalValue(): BigDecimal = readNumber { delegate.decimalValue }

    override fun getNumberValue(): Number = readNumber { delegate.numberValue }

    override fun getNumberValueExact(): Number = readNumber { delegate.numberValueExact }

    override fun getNumberValueDeferred(): Any = readNumber { delegate.numberValueDeferred }

    override fun getNumberType(): NumberType? = readNumber { delegate.numberType }

    override fun getBigIntegerValue(): BigInteger = readNumber { delegate.bigIntegerValue }

    override fun getDoubleValue(): Double = readNumber { delegate.doubleValue }

    override fun getFloatValue(): Float = readNumber { delegate.floatValue }

    override fun getIntValue(): Int = readNumber { delegate.intValue }

    override fun getLongValue(): Long = readNumber { delegate.longValue }

    override fun getShortValue(): Short = readNumber { delegate.shortValue }

    override fun getByteValue(): Byte = readNumber { delegate.byteValue }

    override fun getValueAsInt(): Int = readNumber { delegate.valueAsInt }

    override fun getValueAsInt(defaultValue: Int): Int = readNumber { delegate.getValueAsInt(defaultValue) }

    override fun getValueAsLong(): Long = readNumber { delegate.valueAsLong }

    override fun getValueAsLong(defaultValue: Long): Long = readNumber { delegate.getValueAsLong(defaultValue) }

    override fun getValueAsDouble(): Double = readNumber { delegate.valueAsDouble }

    override fun getValueAsDouble(defaultValue: Double): Double = readNumber { delegate.getValueAsDouble(defaultValue) }

    private inline fun <T> readNumber(read: () -> T): T = try {
        read()
    } catch (invalid: NumberFormatException) {
        throw StreamReadException(delegate, "Malformed numeric value", invalid)
    }
}
