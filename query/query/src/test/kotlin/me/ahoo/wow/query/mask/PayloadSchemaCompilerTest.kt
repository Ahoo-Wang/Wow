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

package me.ahoo.wow.query.mask

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.schema.QuerySchemaConflictException
import me.ahoo.wow.spi.read.PayloadSchemaReader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.node.JsonNodeFactory

/**
 * The read side's compile of a payload's schema as the node's start asks it (#7725): what a first read refuses, the
 * start is told in the first read's words, the place named below `state`; what a first read compiles, it passes.
 */
class PayloadSchemaCompilerTest {
    private val compiler = PayloadSchemaCompiler()
    private val plain = mapOf("type" to "string")

    @Test
    fun `a schema the read side compiles has no refusal`() {
        val defs = mapOf("a.Note" to mapOf("type" to "object", "properties" to mapOf("note" to plain)))
        compiler.refusal(defs, "a", Manifest.schemaRef("a.Note")).assert().isNull()
    }

    @Test
    fun `a schema the read side refuses is said as a first read says it, the place below state`() {
        val defs = mapOf(
            "a.Wallet" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "cards" to mapOf(
                        "type" to "object",
                        "patternProperties" to mapOf("^.+$" to SENSITIVE),
                    ),
                ),
            ),
        )
        compiler.refusal(defs, "a", Manifest.schemaRef("a.Wallet")).assert().isEqualTo(
            "Masked query schema holds a @Sensitive value below patternProperties at [state.cards], which no read walks.",
        )
    }

    @Test
    fun `a write-only property below a union is refused, as its first read refuses it`() {
        val cvv = mapOf("type" to "string", "writeOnly" to true)
        val card = mapOf("type" to "object", "properties" to mapOf("cvv" to cvv))
        val cash = mapOf("type" to "object", "properties" to mapOf("note" to plain))
        val defs = mapOf(
            "a.Wallet" to mapOf("type" to "object", "properties" to mapOf("payment" to mapOf("oneOf" to listOf(card, cash)))),
        )
        compiler.refusal(defs, "a", Manifest.schemaRef("a.Wallet")).assert()
            .contains("state.payment: the write-only cvv below a union of alternatives")
    }

    @Test
    fun `a custom mask strategy is no refusal of the start, which leaves the strategies to the node's masks`() {
        val defs = mapOf(
            "a.Wallet" to mapOf(
                "type" to "object",
                "properties" to mapOf("pan" to SENSITIVE + ("x-wow-mask" to mapOf("strategy" to "pan"))),
            ),
        )
        compiler.refusal(defs, "a", Manifest.schemaRef("a.Wallet")).assert().isNull()
        // Where the node builds its masks without the strategy, the first read refuses it, as before.
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "a",
                    aggregates = listOf(
                        AggregateManifest("wallet", state = StateManifest(Manifest.schemaRef("a.Wallet"))),
                    ),
                ),
            ),
            defs = defs,
        )
        assertThrows<QuerySchemaConflictException> {
            PayloadMasks(manifest).state(AggregateType("a", "wallet"), JsonNodeFactory.instance.objectNode())
        }.message.assert().contains("Mask strategy [pan] is not registered.")
    }

    @Test
    fun `a refusal is the read side's own, said by its message, and anything else is no refusal`() {
        PayloadSchemaCompiler.reasonOf(QuerySchemaConflictException("refused at [state.a]."))
            .assert().isEqualTo("refused at [state.a].")
        PayloadSchemaCompiler.reasonOf(IllegalArgumentException("x-wow-index must be an array."))
            .assert().isEqualTo("x-wow-index must be an array.")
        PayloadSchemaCompiler.reasonOf(IllegalArgumentException()).assert().isNull()
        PayloadSchemaCompiler.reasonOf(ClassCastException("a defect")).assert().isNull()
        PayloadSchemaCompiler.reasonOf(IllegalStateException("a defect")).assert().isNull()
    }

    @Test
    fun `a failure that is no refusal fails as itself, and the start names what it was compiling`() {
        val defect = ClassCastException("a defect")
        assertThrows<ClassCastException> { PayloadSchemaCompiler.reasonIn(defect) }.assert().isSameAs(defect)
        PayloadSchemaCompiler.reasonIn(IllegalArgumentException("refused.")).assert().isEqualTo("refused.")
        assertThrows<IllegalStateException> { PayloadSchemaCompiler.refusalOf("the state of a.wallet", defect) }
            .also { it.message.assert().isEqualTo("The read side failed on the state of a.wallet: $defect") }
            .cause.assert().isSameAs(defect)
        PayloadSchemaCompiler.refusalOf("the state of a.wallet", QuerySchemaConflictException("refused at [state]."))
            .assert().isEqualTo("the state of a.wallet: refused at [state]")
    }

    @Test
    fun `a malformed schema is a refusal of the read side, not a defect`() {
        val defs = mapOf("a.Wallet" to mapOf("type" to "object", "properties" to mapOf("a" to "oops")))
        compiler.refusal(defs, "a", Manifest.schemaRef("a.Wallet")).assert()
            .isEqualTo("Invalid Manifest schema [schema] at [state.a].")
    }

    @Test
    fun `the query side's compile is the read side the node finds on its class path`() {
        PayloadSchemaReader.load(javaClass.classLoader).map { it.javaClass.name }.assert()
            .containsExactly(PayloadSchemaCompiler::class.java.name)
    }

    private companion object {
        val SENSITIVE = mapOf("type" to "string", "x-wow-sensitive" to mapOf("level" to "confidential"))
    }
}
