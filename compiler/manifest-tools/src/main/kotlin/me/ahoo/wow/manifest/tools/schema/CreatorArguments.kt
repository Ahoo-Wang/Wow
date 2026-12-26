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

package me.ahoo.wow.manifest.tools.schema

import me.ahoo.wow.manifest.tools.model.ValueClassJson
import me.ahoo.wow.manifest.tools.model.ValueClassTypes
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.core.JacksonException
import tools.jackson.databind.JavaType
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.exc.InvalidDefinitionException
import tools.jackson.databind.exc.InvalidFormatException
import tools.jackson.databind.exc.MismatchedInputException
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

/**
 * Whether what the `@JsonCreator` of a value class takes reads what Wow's JSON writes of the value class, which is what
 * it holds where it has no `@JsonValue` function (#11049): a `Long` is written as a number, which a creator that takes a
 * `String` never reads, and one that takes an `Int` reads no longer once it is past an `Int`.
 *
 * It tells by the kind of JSON, an object, an array, a text or another scalar, and asks the reader of each scalar but a
 * text. What a class makes of the kind it is given, a text of another form or an object of other names, is its
 * author's; and what no walk tells, a value of any type or one with a serializer or a deserializer of its author's, is
 * taken to read.
 */
internal class CreatorArguments(private val reader: JsonMapper, private val models: WrittenModels) {
    private enum class Kind { TEXT, SCALAR, ARRAY, OBJECT }

    private val types = ValueClassTypes(reader.typeFactory)

    /** Whether Wow's JSON reads as a [taken] what it writes of a [written]. */
    fun reads(written: JavaType, taken: JavaType): Boolean = reads(written, taken, HashSet())

    /** The same [within] others, of which one asked of again (`value class Tree(val all: List<Tree>)`) says no more. */
    private fun reads(written: JavaType, taken: JavaType, within: MutableSet<Pair<JavaType, JavaType>>): Boolean {
        if (written == taken || !within.add(written to taken)) return true
        if (ValueClassJson.isWriter(written.rawClass.getAnnotation(JsonSerialize::class.java))) return true
        val isValueClassTaken = ValueClassTypes.isValueClass(taken)
        if (isValueClassTaken && ValueClassJson.saysHowItIsRead(taken.rawClass)) return true
        val member = types.memberOf(written).takeUnless { written.isEnumType }
        return when {
            member != null -> reads(member, taken, within)
            ValueClassTypes.isValueClass(written) -> reads(types.innermostHeldBy(written), taken, within)
            isValueClassTaken -> reads(written, types.innermostHeldBy(taken), within)
            else -> reads(nodeOf(written), nodeOf(taken), within)
        }
    }

    /** The same of what is written and taken otherwise than as a value class or by a `@JsonValue` member. */
    private fun reads(from: WrittenNode, to: WrittenNode, within: MutableSet<Pair<JavaType, JavaType>>): Boolean =
        when {
            from is WrittenNode.Reference -> reads(from.content.type, to.type, within)
            to is WrittenNode.Reference -> reads(from.type, to.content.type, within)
            from is WrittenNode.Array && to is WrittenNode.Array -> reads(from.element.type, to.element.type, within)
            from is WrittenNode.Map && to is WrittenNode.Map -> reads(from.value.type, to.value.type, within)
            else -> isKindRead(from, to)
        }

    private fun isKindRead(from: WrittenNode, to: WrittenNode): Boolean {
        val taken = kindOf(to) ?: return true
        // An object is written as one, however it is read.
        return when (if (from is WrittenNode.Object) Kind.OBJECT else kindOf(from)) {
            null -> true
            Kind.OBJECT -> taken == Kind.OBJECT
            // The bytes of a text, and the parts of a date or a time.
            Kind.ARRAY -> to.type.isArrayType || to.type.rawClass.name.startsWith("java.time.")
            Kind.TEXT -> when {
                from is WrittenNode.Enum && to is WrittenNode.Enum -> areSamplesRead(from, to)
                taken == Kind.TEXT -> true
                else -> taken != Kind.SCALAR && areSamplesRead(from, to)
            }
            Kind.SCALAR -> areSamplesRead(from, to)
        }
    }

    /** What JSON a value of [node] is; null where that is not told. */
    private fun kindOf(node: WrittenNode): Kind? = when (node) {
        // Kotlin's own value classes, an unsigned number, are held by the JVM as others.
        is WrittenNode.Scalar -> WireTypes.SCALARS[node.type.rawClass]
            ?.takeUnless { node.type.rawClass.name.startsWith("kotlin.") }
            ?.let { if (it.type == WireTypes.JsonType.STRING) Kind.TEXT else Kind.SCALAR }
        is WrittenNode.Enum ->
            if (node.values.any { it.kind == WrittenNode.JsonKind.STRING }) Kind.TEXT else Kind.SCALAR
        is WrittenNode.Array -> Kind.ARRAY
        is WrittenNode.Map -> Kind.OBJECT
        is WrittenNode.Object -> Kind.OBJECT.takeIf { node.readsProperties }
        is WrittenNode.Union -> Kind.OBJECT.takeIf { node.branches.all { it.node is WrittenNode.Bean } }
        is WrittenNode.Bean, is WrittenNode.Reference, is WrittenNode.Tree, is WrittenNode.Declared,
        is WrittenNode.Unknown,
        -> null
    }

    private fun nodeOf(type: JavaType): WrittenNode {
        val model = models.of(type, StateJson.mapper, reader)
        return model.root.let { if (it is WrittenNode.Bean) model.objectOf(it) else it }
    }

    private fun areSamplesRead(from: WrittenNode, to: WrittenNode): Boolean {
        val scalar = WireTypes.SCALARS[from.type.rawClass]?.type
        val samples = when {
            from is WrittenNode.Enum -> from.values.mapNotNull { constant ->
                constant.value?.let {
                    if (constant.kind == WrittenNode.JsonKind.STRING) reader.writeValueAsString(it) else it
                }
            }
            scalar == WireTypes.JsonType.STRING -> listOf("\"a\"")
            scalar == WireTypes.JsonType.BOOLEAN -> listOf("true")
            else -> {
                val some = if (scalar == WireTypes.JsonType.INTEGER) "1" else "1.5"
                // Of a time told by a number, the greatest number is none.
                listOfNotNull(some, GREATEST[from.type.rawClass.kotlin.javaObjectType]?.takeIf { isNumber(to) })
            }
        }
        return samples.all { isRead(it, to) }
    }

    private fun isNumber(node: WrittenNode): Boolean =
        WireTypes.SCALARS[node.type.rawClass]?.type.let { it == WireTypes.JsonType.INTEGER || it == WireTypes.JsonType.NUMBER }

    /**
     * Whether [json] reads as a value of [node]'s type, a number as the same one. A class of the application's may refuse
     * this value and take others, which is its own to say: neither its constructor's refusal nor a form it asks for is
     * one of the kind.
     */
    private fun isRead(json: String, node: WrittenNode): Boolean {
        val isItsOwn = node !is WrittenNode.Enum && !WireTypes.isPlatform(node.type.rawClass)
        val read = try {
            reader.readValue<Any?>(json, node.type)
        } catch (_: InvalidFormatException) {
            return isItsOwn
        } catch (_: MismatchedInputException) {
            return false
        } catch (_: InvalidDefinitionException) {
            return false
        } catch (_: JacksonException) {
            return isItsOwn
        }
        // Read past its range, a number may be infinite.
        return read !is Number || read.toString().toBigDecimalOrNull()?.compareTo(BigDecimal(json)) == 0
    }

    private companion object {
        /** The greatest value of each number, or one of more digits than any other holds. */
        val GREATEST: Map<Class<*>, String> = listOf(
            Byte::class to Byte.MAX_VALUE.toString(),
            Short::class to Short.MAX_VALUE.toString(),
            Int::class to Int.MAX_VALUE.toString(),
            Long::class to Long.MAX_VALUE.toString(),
            Float::class to Float.MAX_VALUE.toString(),
            Double::class to Double.MAX_VALUE.toString(),
        ).associate { (type, greatest) -> type.javaObjectType to greatest } + mapOf(
            java.math.BigInteger::class.java to "123456789012345678901234567890",
            BigDecimal::class.java to "123456789012345678901234567890.123456789",
            Number::class.java to "123456789012345678901234567890.123456789",
        )
    }
}
