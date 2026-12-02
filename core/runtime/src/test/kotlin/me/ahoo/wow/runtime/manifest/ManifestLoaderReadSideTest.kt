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

package me.ahoo.wow.runtime.manifest

import me.ahoo.test.asserts.assert
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.cluster.accountManifest
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.spi.read.PayloadSchemaReader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.net.URLClassLoader

/** A read side, as a module registers one on the class path, that refuses every payload, saying so. */
class RefusingReader : PayloadSchemaReader {
    override fun refusal(defs: Map<String, Any?>, context: String, schema: String): String =
        "refused at [state]"
}

/** A read side, as a module registers one on the class path, that compiles every payload, recording each it is asked. */
class AcceptingReader : PayloadSchemaReader {
    override fun refusal(defs: Map<String, Any?>, context: String, schema: String): String? {
        asked += schema
        return null
    }

    companion object {
        val asked: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()
    }
}

/**
 * The start holds each own fragment to what the read side compiles (#7725): each state and each event's body it names,
 * asked of the read side, a refusal failing the start beside the fragments' other problems, naming the fragment, the
 * payload and the read side's reason.
 */
class ManifestLoaderReadSideTest {
    @TempDir
    lateinit var classPath: File

    private val mapper = JsonMapper.builder().build()

    /** A read side that refuses the schemas of [refused] keys, recording each payload it is asked of. */
    private class Recording(private val refused: Set<String> = emptySet()) : PayloadSchemaReader {
        val asked = mutableListOf<String>()

        override fun refusal(defs: Map<String, Any?>, context: String, schema: String): String? {
            asked += "$context $schema"
            return "no ${Manifest.schemaKey(schema)} at [state]".takeIf { Manifest.schemaKey(schema) in refused }
        }
    }

    private fun write(path: String, content: ByteArray) {
        File(classPath, path).apply { parentFile.mkdirs() }.writeBytes(content)
    }

    /** A class loader over [classPath] whose one module, the bank's, holds [fragment]. */
    private fun classLoader(fragment: Manifest): ClassLoader {
        write("META-INF/wow/manifest/bank.json", mapper.writeValueAsBytes(ManifestTree.write(fragment)))
        write("META-INF/services/${ModelProvider::class.java.name}", BankModels::class.java.name.toByteArray())
        return URLClassLoader(arrayOf(classPath.toURI().toURL()), javaClass.classLoader)
    }

    private fun problems(loader: ManifestLoader): List<String> =
        assertThrows<ManifestLoadException> { loader.load(NODE_SERVICE) }.problems

    @Test
    fun `a state and an event's body the read side refuses fail the start, naming the fragment and the payload`() {
        val reader = Recording(refused = setOf("Account", "Deposited"))
        val loader = ManifestLoader(classLoader(accountManifest(null, "bank")), mapper, listOf(reader))

        val advice = "; change the schema as the read side says, in the fragment or in the declaration the build " +
            "generates it from"
        problems(loader).assert().containsExactly(
            "fragment META-INF/wow/manifest/bank.json: the read side refuses the state of bank.account, " +
                "#/\$defs/Account: no Account at [state]$advice",
            "fragment META-INF/wow/manifest/bank.json: the read side refuses the body of event Deposited of " +
                "bank.account, #/\$defs/Deposited: no Deposited at [state]$advice",
        )
    }

    @Test
    fun `the read side is asked of each own state and event's body once, and never of a command`() {
        val reader = Recording()
        ManifestLoader(classLoader(accountManifest(null, "bank")), mapper, listOf(reader)).load(NODE_SERVICE)

        reader.asked.assert().containsExactly("bank #/\$defs/Account", "bank #/\$defs/Deposited")
    }

    @Test
    fun `a fragment whose references dangle is not asked of the read side, its references being its problem`() {
        val bank = accountManifest(null, "bank")
        val reader = Recording(refused = setOf("Account", "Deposited"))
        val loader = ManifestLoader(classLoader(bank.copyWith(defs = bank.defs - "Deposit")), mapper, listOf(reader))

        problems(loader).single().assert().startsWith(
            "fragment META-INF/wow/manifest/bank.json refers to schemas it does not hold: #/\$defs/Deposit;",
        )
        reader.asked.assert().isEmpty()
    }

    @Test
    fun `the read side is the one the class path registers, and a node without one asks nothing`() {
        val loader = classLoader(accountManifest(null, "bank"))
        val services = File(classPath, "META-INF/services/${PayloadSchemaReader::class.java.name}")
        AcceptingReader.asked.clear()

        // One that compiles each payload is asked of each, and the node starts.
        write(services.relativeTo(classPath).path, AcceptingReader::class.java.name.toByteArray())
        ManifestLoader(loader).load(NODE_SERVICE).contexts.map { it.name }.assert().containsExactly("bank")
        AcceptingReader.asked.assert().containsExactly("#/\$defs/Account", "#/\$defs/Deposited")

        // Without one, none is asked, and the node starts all the same.
        services.delete().assert().isTrue()
        ManifestLoader(loader).load(NODE_SERVICE).contexts.map { it.name }.assert().containsExactly("bank")
        AcceptingReader.asked.assert().hasSize(2)

        write(services.relativeTo(classPath).path, RefusingReader::class.java.name.toByteArray())
        problems(ManifestLoader(loader)).assert().hasSize(2).allSatisfy { it.assert().contains(": refused at [") }
    }

    @Test
    fun `a read side that fails otherwise than by a refusal fails the start as itself, naming the fragment`() {
        val defect = ClassCastException("a defect of the read side")
        val loader = ManifestLoader(
            classLoader(accountManifest(null, "bank")),
            mapper,
            listOf(PayloadSchemaReader { _, _, _ -> throw defect }),
        )

        val failure = assertThrows<IllegalStateException> { loader.load(NODE_SERVICE) }
        failure.assert().isNotInstanceOf(ManifestLoadException::class.java)
        failure.message.assert().isEqualTo(
            "fragment META-INF/wow/manifest/bank.json: the read side failed on the state of bank.account, " +
                "#/\$defs/Account: java.lang.ClassCastException: a defect of the read side",
        )
        failure.cause.assert().isSameAs(defect)
    }

    @Test
    fun `a read side's defect keeps the fragments' other problems in its failure`() {
        val bank = accountManifest(null, "bank")
        val ledger = accountManifest(null, "ledger")
        val dangling = ManifestTree.write(ledger.copyWith(defs = ledger.defs - "Deposit"))
        write("META-INF/wow/manifest/ledger.json", mapper.writeValueAsBytes(dangling))
        val loader = classLoader(bank)
        write(
            "META-INF/services/${ModelProvider::class.java.name}",
            listOf(BankModels::class.java, LedgerModels::class.java).joinToString("\n") { it.name }.toByteArray(),
        )
        val defect = ClassCastException("a defect of the read side")

        val failure = assertThrows<IllegalStateException> {
            ManifestLoader(loader, mapper, listOf(PayloadSchemaReader { _, _, _ -> throw defect })).load(NODE_SERVICE)
        }
        failure.message.assert().startsWith(
            "fragment META-INF/wow/manifest/bank.json: the read side failed on the state of bank.account, ",
        ).contains(
            "The Manifest fragments could not be read:\n- fragment META-INF/wow/manifest/ledger.json refers to " +
                "schemas it does not hold: #/\$defs/Deposit;",
        )
        failure.cause.assert().isSameAs(defect)
    }
}
