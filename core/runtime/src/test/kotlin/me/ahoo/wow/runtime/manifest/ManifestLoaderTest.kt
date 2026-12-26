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
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.MissingDependencyException
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CLASS_KEYWORD
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.ContractException
import me.ahoo.wow.manifest.FrameworkErrors
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestConflictException
import me.ahoo.wow.manifest.ManifestTree
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.SubscriptionStart
import me.ahoo.wow.manifest.SystemCommands
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.runtime.cluster.LoopbackClusterChannel
import me.ahoo.wow.runtime.cluster.accountManifest
import me.ahoo.wow.runtime.node.InMemoryBackends
import me.ahoo.wow.runtime.node.NODE_SERVICE
import me.ahoo.wow.runtime.node.ServiceNode
import me.ahoo.wow.runtime.node.accountModel
import me.ahoo.wow.spi.SystemCommandGroups
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.io.File
import java.net.URLClassLoader
import java.time.Clock

/** The module of context `bank`, as the compiler generates its binding index. */
class BankModels : ModelProvider {
    override val context = "bank"
    override val binding: Int = ModelProvider.BINDING
    override val fragment = "META-INF/wow/manifest/bank.json"

    override fun models(dependencies: Dependencies): List<AggregateModel<*>> = listOf(accountModel(context))
}

/** The module of context `ledger`. */
class LedgerModels : ModelProvider {
    override val context = "ledger"
    override val binding: Int = ModelProvider.BINDING
    override val fragment = "META-INF/wow/manifest/ledger.json"

    override fun models(dependencies: Dependencies): List<AggregateModel<*>> = listOf(accountModel(context))
}

/** A module whose models take a [Clock]. */
class ClockedModels : ModelProvider {
    override val context = "bank"
    override val binding: Int = ModelProvider.BINDING
    override val fragment = "META-INF/wow/manifest/bank.json"

    override fun models(dependencies: Dependencies): List<AggregateModel<*>> {
        dependencies.get(Clock::class.java)
        return listOf(accountModel(context))
    }
}

/** A module that provides a model of another context than its own. */
class MisplacedModels : ModelProvider {
    override val context = "ledger"
    override val binding: Int = ModelProvider.BINDING
    override val fragment = "META-INF/wow/manifest/ledger.json"

    override fun models(dependencies: Dependencies): List<AggregateModel<*>> = listOf(accountModel("bank"))
}

/** The runtime finds the fragments of a service through the binding index and merges them (decisions D74, D107). */
class ManifestLoaderTest {
    @TempDir
    lateinit var classPath: File

    private val mapper = JsonMapper.builder().build()

    private fun write(path: String, content: ByteArray) {
        File(classPath, path).apply { parentFile.mkdirs() }.writeBytes(content)
    }

    private fun fragment(name: String, manifest: Manifest) =
        write("META-INF/wow/manifest/$name.json", mapper.writeValueAsBytes(ManifestTree.write(manifest)))

    /** A class loader over [classPath] that registers [providers] as the compiler does. */
    private fun classLoader(vararg providers: Class<out ModelProvider>): ClassLoader {
        write(
            "META-INF/services/${ModelProvider::class.java.name}",
            providers.joinToString("\n") { it.name }.toByteArray(),
        )
        return URLClassLoader(arrayOf(classPath.toURI().toURL()), javaClass.classLoader)
    }

    @Test
    fun `the fragments of the registered providers merge into the service's Manifest, which its models match`() {
        fragment("bank", accountManifest(null, "bank"))
        fragment("ledger", accountManifest(null, "ledger"))
        val classLoader = classLoader(BankModels::class.java, LedgerModels::class.java)

        val manifest = ManifestLoader(classLoader).load(ServiceInfo(NODE_SERVICE, "1.0.0"))

        manifest.service.assert().isEqualTo(ServiceInfo(NODE_SERVICE, "1.0.0"))
        manifest.contexts.map { it.name }.assert().containsExactly("bank", "ledger")
        manifest.errors.assert().isEqualTo(FrameworkErrors.ALL)
        val models = ServiceNode.models(Dependencies.NONE, ModelProvider.load(classLoader))
        models.map { it.type.toString() }.assert().containsExactly("bank.account", "ledger.account")
        val node = ServiceNode(
            NODE_SERVICE,
            "node-1",
            "node-1.internal:9090",
            models,
            manifest,
            InMemoryBackends(),
            LoopbackClusterChannel(),
        )
        node.contexts.keys.assert().containsExactly("bank", "ledger")
        ManifestLoader(classLoader).load(NODE_SERVICE).service.assert().isEqualTo(ServiceInfo(NODE_SERVICE))
    }

    @Test
    fun `a system command a saga's fragment refers to by its class should be served by its system name`() {
        // The node names what the build names (ManifestAssembly): every system command a saga sends.
        val sent = SystemCommandGroups.SENT_BY_A_SAGA.commands
        val bank = accountManifest(null, "bank")
        val saga = SubscriptionManifest(
            name = "OpsSaga.onAccount",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource("bank", listOf("account")),
            function = FunctionManifest(FunctionKind.SAGA, "bank", "OpsSaga", "onAccount"),
            derives = sent.values.map { Manifest.schemaRef(it.name) },
        )
        fragment(
            "bank",
            bank.copyWith(
                contexts = bank.contexts.map { it.copyWith(subscriptions = listOf(saga)) },
                defs = bank.defs + sent.values.associate { it.name to mapOf("type" to "object", CLASS_KEYWORD to it.name) },
            ),
        )
        val manifest = ManifestLoader(classLoader(BankModels::class.java)).load(ServiceInfo(NODE_SERVICE, "1.0.0"))
        manifest.contexts.single().subscriptions.single().derives.assert().containsExactlyElementsOf(sent.keys.sorted())
        manifest.defs.keys.assert().doesNotContainAnyElementsOf(sent.values.map { it.name })
    }

    @Test
    fun `a fragment that names a schema it does not hold fails the start, naming the reference and the fragment`() {
        // A fragment the build did not write: it names the schemas of Deposit and Deposited, and holds neither. The
        // other fragment names no schema.
        val bank = accountManifest(null, "bank")
        fragment("bank", bank.copyWith(defs = bank.defs - "Deposit" - "Deposited"))
        fragment("ledger", Manifest(contexts = listOf(ContextManifest("ledger"))))
        val classLoader = classLoader(BankModels::class.java, LedgerModels::class.java)

        val problems = assertThrows<ManifestLoadException> { ManifestLoader(classLoader).load(NODE_SERVICE) }.problems
        problems.single().assert().isEqualTo(
            "fragment META-INF/wow/manifest/bank.json refers to schemas it does not hold: #/\$defs/Deposit, " +
                "#/\$defs/Deposited; generate the fragment with the Wow Gradle plugin, which writes every schema it " +
                "names, or give it these schemas",
        )
    }

    @Test
    fun `fragments that each hold the schemas they name assemble to a Manifest that holds every schema reached`() {
        // The assembly adds no reference and keeps the schema of each its members make, and of those reached from them:
        // the start checks the fragments alone. Deposit's schema refers to Amount, which each fragment holds too.
        val deposit = mapOf("type" to "object", "properties" to mapOf("amount" to Manifest.refSchema("Amount")))
        val (bank, ledger) = listOf("bank", "ledger").map { context ->
            accountManifest(null, context).let {
                it.copyWith(defs = it.defs + ("Deposit" to deposit) + ("Amount" to mapOf("type" to "integer")))
            }
        }
        listOf(bank, ledger).forEach { it.danglingSchemaRefs.assert().isEmpty() }
        fragment("bank", bank)
        fragment("ledger", ledger)

        val manifest = ManifestLoader(classLoader(BankModels::class.java, LedgerModels::class.java)).load(NODE_SERVICE)
        manifest.schemaRefs.assert().contains(Manifest.schemaRef("Deposit"))
        manifest.defs.keys.assert().contains("Deposit", "Amount")
        manifest.unresolvedSchemaRefs.assert().isEmpty()
        manifest.danglingSchemaRefs.assert().isEmpty()
    }

    @Test
    fun `a fragment whose schema refers to a definition it does not hold fails the start, naming it`() {
        // The schema of Deposit is held, and its amount refers to a definition the fragment lacks.
        val bank = accountManifest(null, "bank")
        val deposit = mapOf("type" to "object", "properties" to mapOf("amount" to mapOf("\$ref" to "#/\$defs/Amount")))
        fragment("bank", bank.copyWith(defs = bank.defs + ("Deposit" to deposit)))

        val problems = assertThrows<ManifestLoadException> {
            ManifestLoader(classLoader(BankModels::class.java)).load(NODE_SERVICE)
        }.problems
        problems.single().assert()
            .startsWith("fragment META-INF/wow/manifest/bank.json refers to schemas it does not hold: #/\$defs/Amount;")
    }

    @Test
    fun `a hand-written fragment whose schema holds a value that reads like a reference starts (#7697)`() {
        // No definition is named Legacy: each value is a value, and the fragment holds every schema it refers to.
        val legacy = "#/\$defs/Legacy"
        val bank = accountManifest(null, "bank")
        val classLoader = classLoader(BankModels::class.java)
        listOf(
            "const" to legacy,
            "enum" to listOf(legacy),
            "default" to legacy,
            "examples" to listOf(legacy),
            "description" to legacy,
            "title" to legacy,
            "\$comment" to legacy,
        ).filterNot { (key, value) ->
            val kind = mapOf("type" to "string", key to value)
            val deposit = mapOf("type" to "object", "properties" to mapOf("kind" to kind))
            fragment("bank", bank.copyWith(defs = bank.defs + ("Deposit" to deposit)))

            runCatching { ManifestLoader(classLoader).load(NODE_SERVICE).defs["Deposit"] == deposit }
                .getOrElse { false }
        }.map { it.first }.assert().isEmpty()
    }

    @Test
    fun `a state's, a command's or an event's schema that is no reference into $defs fails the start, naming it`() {
        // The fragment holds a schema under each name; it refers to one of them by the name, not by #/$defs/<name>.
        val bank = accountManifest(null, "bank")
        val account = bank.contexts.single().aggregates.single()
        val deposit = account.commands.first().also { it.name.assert().isEqualTo("Deposit") }
        val classLoader = classLoader(BankModels::class.java)
        listOf(
            Triple("state", "Account", account.copyWith(state = StateManifest("Account"))),
            Triple(
                "commands[0]",
                "Deposit",
                account.copyWith(commands = listOf(deposit.copyWith(schema = "Deposit")) + account.commands.drop(1)),
            ),
            Triple(
                "events[0]",
                "Deposited",
                account.copyWith(events = account.events.map { it.copyWith(schema = "Deposited") }),
            ),
        ).forEach { (member, value, changed) ->
            fragment("bank", bank.copyWith(contexts = bank.contexts.map { it.copyWith(aggregates = listOf(changed)) }))

            val problems = assertThrows<ManifestLoadException> { ManifestLoader(classLoader).load(NODE_SERVICE) }
                .problems
            problems.single().assert().isEqualTo(
                "fragment META-INF/wow/manifest/bank.json is not a Manifest: manifest.contexts[0].aggregates[0]." +
                    "$member.schema is not a schema reference (#/\$defs/<key>): $value",
            )
        }
    }

    @Test
    fun `a subscription's, a schedule's, a route's or a system command's reference to a schema not held fails the start`() {
        val bank = accountManifest(null, "bank")
        val context = bank.contexts.single()
        val missing = Manifest.schemaRef("Missing")
        val saga = SubscriptionManifest(
            name = "OpsSaga.onAccount",
            kind = SubscriptionKind.SAGA,
            source = SubscriptionSource("bank", listOf("account")),
            function = FunctionManifest(FunctionKind.SAGA, "bank", "OpsSaga", "onAccount"),
            derives = listOf(missing),
        )
        val audit = ServiceRouteManifest(
            "audit",
            RouteManifest("GET", "/bank/audit"),
            response = Manifest.refSchema("Missing"),
        )
        val jobs = SystemCommands.jobs("bank")
        val classLoader = classLoader(BankModels::class.java)
        listOf(
            context.copyWith(subscriptions = listOf(saga)) to listOf(missing),
            context.copyWith(aggregates = context.aggregates.map { it.copyWith(schedules = listOf(missing)) }) to
                listOf(missing),
            context.copyWith(routes = listOf(audit)) to listOf(missing),
            context.copyWith(commands = jobs) to jobs.map { it.schema }.sorted(),
        ).forEach { (changed, references) ->
            fragment("bank", bank.copyWith(contexts = listOf(changed)))

            val problems = assertThrows<ManifestLoadException> { ManifestLoader(classLoader).load(NODE_SERVICE) }
                .problems
            problems.single().assert().startsWith(
                "fragment META-INF/wow/manifest/bank.json refers to schemas it does not hold: " +
                    "${references.joinToString()}; ",
            )
        }
    }

    @Test
    fun `fragments that name schemas they do not hold are listed together, and beside one that does not read`() {
        val bank = accountManifest(null, "bank")
        val ledger = accountManifest(null, "ledger")
        fragment("bank", bank.copyWith(defs = bank.defs - "Deposit"))
        fragment("ledger", ledger.copyWith(defs = ledger.defs - "Deposited"))
        val classLoader = classLoader(BankModels::class.java, LedgerModels::class.java)
        val held = "; generate the fragment with the Wow Gradle plugin, which writes every schema it names, or give " +
            "it these schemas"
        fun problem(fragment: String, reference: String) =
            "fragment META-INF/wow/manifest/$fragment.json refers to schemas it does not hold: #/\$defs/$reference$held"

        assertThrows<ManifestLoadException> { ManifestLoader(classLoader).load(NODE_SERVICE) }.problems.assert()
            .containsExactly(
                problem("bank", "Deposit"),
                problem("ledger", "Deposited"),
            )

        write("META-INF/wow/manifest/ledger.json", "{ not json".toByteArray())
        val problems = assertThrows<ManifestLoadException> { ManifestLoader(classLoader).load(NODE_SERVICE) }.problems
        problems.size.assert().isEqualTo(2)
        problems[0].assert().startsWith("fragment META-INF/wow/manifest/ledger.json is not JSON")
        problems[1].assert().isEqualTo(problem("bank", "Deposit"))
    }

    @Test
    fun `conflicting fragments fail with every conflict listed`() {
        // Both fragments declare context bank, with its aggregate, command and event.
        fragment("bank", accountManifest(null, "bank"))
        fragment("ledger", accountManifest(null, "bank"))
        val classLoader = classLoader(BankModels::class.java, LedgerModels::class.java)

        val conflicts = assertThrows<ManifestConflictException> { ManifestLoader(classLoader).load(NODE_SERVICE) }
            .conflicts
        conflicts.assert().contains(
            "context bank is declared by META-INF/wow/manifest/bank.json and META-INF/wow/manifest/ledger.json",
        )
        conflicts.any { it.startsWith("command type bank.account.Deposit is declared by") }.assert().isTrue()
        conflicts.any { it.startsWith("event type bank.account.Deposited is declared by") }.assert().isTrue()
    }

    @Test
    fun `fragments that are missing or not a Manifest fail with each one listed`() {
        write("META-INF/wow/manifest/bank.json", "{ not json".toByteArray())
        val classLoader = classLoader(BankModels::class.java, LedgerModels::class.java)

        val problems = assertThrows<ManifestLoadException> { ManifestLoader(classLoader).load(NODE_SERVICE) }.problems

        problems.size.assert().isEqualTo(2)
        problems[0].assert().startsWith("fragment META-INF/wow/manifest/bank.json is not JSON")
        problems[1].assert().isEqualTo("fragment META-INF/wow/manifest/ledger.json is not on the class path")
        write("META-INF/wow/manifest/bank.json", """{"format": 0}""".toByteArray())
        assertThrows<ManifestLoadException> { ManifestLoader(classLoader).read("META-INF/wow/manifest/bank.json") }
            .problems.single().assert().startsWith("fragment META-INF/wow/manifest/bank.json is not a Manifest")
    }

    @Test
    fun `a fragment two class path entries hold should fail, naming both`(@TempDir other: File) {
        // Two modules of one project path from two builds: reading one bank.json alone would drop a context.
        fragment("bank", accountManifest(null, "bank"))
        File(other, "META-INF/wow/manifest/bank.json").apply { parentFile.mkdirs() }
            .writeBytes(mapper.writeValueAsBytes(ManifestTree.write(accountManifest(null, "savings"))))
        val jar = File(other, "savings.jar")
        java.util.zip.ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(java.util.zip.ZipEntry("META-INF/wow/manifest/bank.json"))
            zip.write(File(other, "META-INF/wow/manifest/bank.json").readBytes())
            zip.closeEntry()
        }
        classLoader(BankModels::class.java)
        val classLoader = URLClassLoader(arrayOf(classPath.toURI().toURL(), jar.toURI().toURL()), javaClass.classLoader)

        val problem = assertThrows<ManifestLoadException> { ManifestLoader(classLoader).load(NODE_SERVICE) }
            .problems.single()
        problem.assert().startsWith("fragment META-INF/wow/manifest/bank.json is in ${classPath.path}")
            .contains(
                " and savings.jar: ",
                "bounded context and module project path",
                "keep one version of the module",
            )
    }

    @Test
    fun `two polyrepo domain jars of different contexts on one class path load cleanly when selected (#11355)`(
        @TempDir jarsDir: File,
    ) {
        fun domainJar(jarName: String, context: String): File {
            val jar = File(jarsDir, jarName)
            val entry = "META-INF/wow/manifest/$context/domain.json"
            val bytes = mapper.writeValueAsBytes(ManifestTree.write(accountManifest(null, context)))
            java.util.zip.ZipOutputStream(jar.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry(entry))
                zip.write(bytes)
                zip.closeEntry()
            }
            return jar
        }
        fun provider(context: String) = object : ModelProvider {
            override val context = context
            override val binding: Int = ModelProvider.BINDING
            override val fragment = "META-INF/wow/manifest/$context/domain.json"
            override fun models(dependencies: Dependencies): List<AggregateModel<*>> = listOf(accountModel(context))
        }
        val ordersJar = domainJar("service-a-domain-1.0.0.jar", "orders")
        val billingJar = domainJar("service-b-domain-1.0.0.jar", "billing")
        val loader =
            URLClassLoader(arrayOf(ordersJar.toURI().toURL(), billingJar.toURI().toURL()), javaClass.classLoader)

        loader.use { cl ->
            val orders = ManifestLoader(cl).load(ServiceInfo("orders-service"), listOf(provider("orders")))
            val billing = ManifestLoader(cl).load(ServiceInfo("billing-service"), listOf(provider("billing")))
            orders.contexts.map { it.name }.assert().containsExactly("orders")
            billing.contexts.map { it.name }.assert().containsExactly("billing")
        }
    }

    @Test
    fun `models whose dependency is missing fail the start`() {
        assertThrows<MissingDependencyException> { ServiceNode.models(Dependencies.NONE, listOf(ClockedModels())) }
            .type.assert().isEqualTo(Clock::class.java)
        ServiceNode.models(Dependencies.of(Clock.systemUTC()), listOf(ClockedModels())).size.assert().isEqualTo(1)
    }

    @Test
    fun `a provider's models are of its own context`() {
        assertThrows<IllegalArgumentException> { ServiceNode.models(Dependencies.NONE, listOf(MisplacedModels())) }
            .message.assert().contains("bank.account")
    }

    /** A peer contract of `billing`, its commands of the classes [classes]. */
    private fun peerContract(vararg classes: String) {
        val peer = Manifest(
            contexts = listOf(
                ContextManifest(
                    "billing",
                    aggregates = listOf(
                        AggregateManifest(
                            "invoice",
                            state = StateManifest(Manifest.schemaRef("billing.invoice")),
                            commands = classes.map {
                                val simple = it.substringAfterLast('.')
                                CommandManifest(simple, schema = Manifest.schemaRef("billing.invoice.$simple"))
                            },
                        ),
                    ),
                ),
            ),
            defs = buildMap {
                put("billing.invoice", mapOf("type" to "object", CLASS_KEYWORD to "billing.InvoiceState"))
                classes.forEach {
                    put("billing.invoice.${it.substringAfterLast('.')}", mapOf("type" to "object", CLASS_KEYWORD to it))
                }
            },
        )
        write("META-INF/wow/contract.json", mapper.writeValueAsBytes(ManifestTree.write(peer)))
    }

    @Test
    fun `a peer contract of whose classes some are present should fail startup, naming the contract and the types`() {
        fragment("bank", accountManifest(null, "bank"))
        peerContract("billing.Issue", ManifestLoaderTest::class.java.name)
        val classLoader = classLoader(BankModels::class.java)

        assertThrows<ContractException> { ManifestLoader(classLoader).load(NODE_SERVICE) }.problems.single().assert()
            .startsWith("billing.Issue, which the contract in ")
            .contains("lists for context billing, is in no class path entry, while the context's other classes are in ")
    }

    @Test
    fun `a peer contract of whose classes none are present should be addressed by JSON, in silence`() {
        fragment("bank", accountManifest(null, "bank"))
        peerContract("billing.Issue")
        val classLoader = classLoader(BankModels::class.java)

        ManifestLoader(classLoader).load(NODE_SERVICE).contexts.map { it.name }.assert().containsExactly("bank")
    }

    @Test
    fun `a subscription of another context's events that no peer contract lists should fail startup, naming it`() {
        // A handler of another context's events by type never reaches a running node unresolved (#6840): the Manifest's
        // assembly fails the start, so no node reads its own context's log for it.
        val peerHandler = SubscriptionManifest(
            name = "Billing.onCharged",
            kind = SubscriptionKind.PROJECTION,
            source = SubscriptionSource(
                events = listOf("Charged"),
                nullableState = true,
                eventSchemas = listOf(Manifest.schemaRef("billing.Charged")),
            ),
            function = FunctionManifest(FunctionKind.PROJECT, "bank", "Billing", "onCharged"),
            start = SubscriptionStart.BEGINNING,
        )
        val bank = accountManifest(null, "bank")
        // The fragment holds the peer event's schema, as a completed fragment does.
        fragment(
            "bank",
            bank.copyWith(
                contexts = bank.contexts.map { it.copyWith(subscriptions = listOf(peerHandler)) },
                defs = bank.defs + ("billing.Charged" to mapOf("type" to "object", CLASS_KEYWORD to "billing.Charged")),
            ),
        )
        val classLoader = classLoader(BankModels::class.java)

        assertThrows<ContractException> { ManifestLoader(classLoader).load(NODE_SERVICE) }.problems.single().assert()
            .contains("subscription bank/Billing.onCharged takes billing.Charged, which no peer contract")
    }

    @Test
    fun `node start refuses own fragment schemas outside the closed dialect, including unknown x-wow keywords (#10490)`() {
        val bank = accountManifest(null, "bank")
        val classLoader = classLoader(BankModels::class.java)
        listOf(
            "patternProperties" to mapOf(
                "type" to "object",
                "patternProperties" to mapOf("^x-" to mapOf("type" to "string")),
            ),
            "not" to mapOf(
                "type" to "object",
                "properties" to mapOf("note" to mapOf("not" to emptyMap<String, Any>())),
            ),
            "type" to mapOf("type" to "text"),
            "x-wow-future" to mapOf("type" to "string", "x-wow-future" to true),
        ).forEach { (needle, badSchema) ->
            fragment("bank", bank.copyWith(defs = bank.defs + ("Deposit" to badSchema)))
            assertThrows<ManifestLoadException> {
                ManifestLoader(classLoader).load(NODE_SERVICE)
            }.problems.single().assert().describedAs(needle).contains(
                "fragment META-INF/wow/manifest/bank.json",
                needle,
            )
        }
    }

    @Test
    fun `node start reads a peer contract with an unknown x-wow keyword, while refusing a plain unknown keyword (#10490)`() {
        fragment("bank", accountManifest(null, "bank"))
        val classLoader = classLoader(BankModels::class.java)

        val peerWithFutureWow = Manifest(
            contexts = listOf(
                ContextManifest(
                    "billing",
                    aggregates = listOf(
                        AggregateManifest(
                            "invoice",
                            state = StateManifest(Manifest.schemaRef("billing.invoice")),
                            commands = listOf(
                                CommandManifest("Issue", schema = Manifest.schemaRef("billing.invoice.Issue")),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf(
                "billing.invoice" to mapOf("type" to "object", CLASS_KEYWORD to "billing.InvoiceState"),
                "billing.invoice.Issue" to mapOf(
                    "type" to "object",
                    CLASS_KEYWORD to "billing.Issue",
                    "x-wow-later" to true,
                    "properties" to mapOf(
                        "secret" to mapOf(
                            "type" to "string",
                            "x-wow-sensitive" to mapOf("level" to "later", "extra" to true),
                        ),
                    ),
                ),
            ),
        )
        write("META-INF/wow/contract.json", mapper.writeValueAsBytes(ManifestTree.write(peerWithFutureWow)))
        ManifestLoader(classLoader).load(NODE_SERVICE).contexts.map { it.name }.assert().containsExactly("bank")

        val peerWithPlainUnknown = peerWithFutureWow.copyWith(
            defs = peerWithFutureWow.defs + (
                "billing.invoice.Issue" to mapOf(
                    "type" to "object",
                    "patternProperties" to mapOf("^x-" to mapOf("type" to "string")),
                )
                ),
        )
        write("META-INF/wow/contract.json", mapper.writeValueAsBytes(ManifestTree.write(peerWithPlainUnknown)))
        assertThrows<ContractException> {
            ManifestLoader(classLoader).load(NODE_SERVICE)
        }.problems.single().assert().contains("patternProperties")
    }
}
