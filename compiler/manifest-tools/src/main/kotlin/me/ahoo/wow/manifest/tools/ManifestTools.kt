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

import me.ahoo.wow.manifest.ContractClasses
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ManifestAssembly
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.manifest.PeerContracts
import me.ahoo.wow.manifest.PeerSources
import me.ahoo.wow.manifest.ServiceBuild
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.openapi.ManifestOpenApi
import me.ahoo.wow.spi.SystemCommandGroups
import java.io.File
import java.util.function.Consumer

/**
 * What the plugin's workers run: the plugin resolves these tools (victools, Jackson, the kernel) into
 * a configuration of the build's project and loads them in an isolated class loader, so none of them reaches the
 * build script's class path. The plugin calls these functions by name, through reflection, and passes only JDK
 * types across that boundary.
 */
object ManifestTools {
    /**
     * Validates each declared schema in [schemaOverrides] and writes them deterministically (sorted keys, UTF-8) to
     * [SchemaOverrideResources.RESOURCE] under [output], which it clears first; with no overrides, writes no file.
     * What the Gradle plugin's `generateWowSchemaOverrides` does.
     */
    @JvmStatic
    fun writeSchemaOverrides(schemaOverrides: Map<String, String>, output: File) {
        SchemaOverrideResources.write(schemaOverrides, output)
    }

    /**
     * Completes the compiler's [fragment] into [output] ([SchemaIntrospector]). The classes it refers to are loaded
     * from this object's class loader, the worker's, which holds the module's classes. A completed fragment that holds
     * a reference whose schema it does not fails, naming it ([SchemaReferences]), and so does a state whose query
     * constants name a path its schema does not hold ([StateQueryFields]).
     */
    @JvmStatic
    fun completeFragment(fragment: File, output: File, schemaOverrides: Map<String, String>) {
        // One run: its checks share one walk of each payload's model, which the run drops at its end.
        val models = WrittenModels()
        val introspector = SchemaIntrospector(ManifestTools::class.java.classLoader, schemaOverrides, models)
        val completed = introspector.complete(ManifestJson.read(fragment))
        SchemaReferences.check(completed, "The completed fragment ${fragment.name}")
        val unqueryable = StateQueryFields.problems(completed, ManifestTools::class.java.classLoader)
        check(unqueryable.isEmpty()) { StateQueryFields.problem(unqueryable) }
        ManifestJson.write(completed, output)
    }

    /**
     * Assembles the fragments found in the [classpath] entries into [output] as the node does at startup
     * ([ManifestAssembly]), each named after its entry's owner in [owners] (a project or a module, by the entry's
     * path), describing the service [serviceOf] names: the one the contracts of its contexts and its own [serviceName]
     * agree on. Fails on two fragments of one name ([fragmentsOf]); on a contract whose classes its types lack
     * ([ContractClasses]); on a fragment that refers to a schema it does not hold, before it assembles
     * ([SchemaReferences]), as a node's start refuses one, so that every reference the assembled Manifest's members
     * make, and every one of a schema they reach, has its schema (the assembly adds none); on a conflict; on another
     * context's event a handler takes whose aggregate the peer contracts on the [classpath] do not say ([PeerSources],
     * naming the entry its class is in); or on a command a saga derives or calls by its class that neither a context
     * of the service nor a peer contract on the [classpath] decides, or a call of a system command or of a command of
     * the service's own context ([untakenCommands]). A peer contract holding a value this version does not know, from
     * a peer on the next minor version, is read as a node reads it, and what it leaves out is told to [warn]
     * ([ManifestJson.contract]). Returns the number of fragments merged.
     */
    @JvmStatic
    fun merge(
        classpath: List<File>,
        owners: Map<String, String>,
        serviceName: String?,
        defaultServiceName: String,
        serviceVersion: String?,
        output: File,
        warn: Consumer<String> = Consumer {},
    ): Int {
        val fragments = fragmentsOf(classpath, owners)
        checkModelProviders(classpath, owners)
        val contracts = classpath.mapNotNull { entry ->
            ManifestJson.contract(entry, warn::accept)?.let {
                ManifestFragment(owners[entry.path] ?: entry.name, it.manifest)
            }
        }
        val service = serviceOf(fragments, contracts, serviceName, defaultServiceName)
        // Where a class is on the class path, named by its entry's owner: a contract's classes must all be there.
        val classes = ClassPath(classpath)
        val locate: (String) -> String? = { binary -> classes.entryOf(binary)?.let { owners[it.path] ?: it.name } }
        val mismatched = contracts.flatMap { ContractClasses.problems(it, locate) }
        check(mismatched.isEmpty()) {
            "The contracts on the class path do not match their types:\n" + mismatched.joinToString("\n") { "- $it" }
        }
        // A node checks each of its fragments by itself (ManifestLoader): so does its build.
        fragments.forEach {
            SchemaReferences.check(it.manifest, "The fragment ${it.source}")
            SchemaReferences.checkPayloadSchemas(it.manifest, "The fragment ${it.source}")
        }
        val served = fragments.flatMap { it.manifest.contexts }.map { it.name }
        val peerConflicts = PeerContracts.conflicts(PeerContracts.outside(served, contracts))
        check(peerConflicts.isEmpty()) {
            "Conflicting peer contracts on the class path:\n" + peerConflicts.joinToString("\n") { "- $it" }
        }
        val manifest = ManifestAssembly.assemble(
            fragments,
            ServiceInfo(service, serviceVersion),
            contracts.map { it.manifest },
            SystemCommandGroups.SENT_BY_A_SAGA.namesByClass,
            locate,
        )
        val untaken = untakenCommands(manifest, contracts.map { it.manifest })
        check(untaken.isEmpty()) { untakenProblem(untaken) }
        ManifestJson.write(manifest, output)
        return fragments.size
    }

    /**
     * Writes into [output] the service the merged [manifest] names and the contexts it serves ([ServiceBuild]), which
     * the service module's jar carries at [ServiceBuild.RESOURCE] and the node compares the name it runs under with.
     */
    @JvmStatic
    fun writeServiceBuild(manifest: File, output: File) {
        output.parentFile.mkdirs()
        output.writeText(ManifestJson.pretty(ServiceBuild.treeOf(ManifestJson.read(manifest))) + "\n")
    }

    /**
     * The fragments of the [classpath] entries, each named by its entry's owner in [owners] and its resource
     * (`project ':shop-domain' META-INF/wow/manifest/shop-domain.json`), the entry's file name when it has none.
     *
     * @throws IllegalStateException when two entries hold a fragment of one name: the node reads one of them alone at
     * startup, dropping the other's contexts, so the build refuses them, naming both owners.
     */
    internal fun fragmentsOf(classpath: List<File>, owners: Map<String, String>): List<ManifestFragment> {
        val found = classpath.flatMap { entry ->
            val owner = owners[entry.path] ?: entry.name
            ManifestJson.fragments(entry).map { fragment ->
                val resource = ManifestJson.resourceOf(fragment.source)
                resource to ManifestFragment("$owner $resource", fragment.manifest)
            }
        }
        val duplicates = found.groupBy({ it.first }, { it.second.source.substringBeforeLast(' ') })
            .filterValues { it.size > 1 }
        check(duplicates.isEmpty()) {
            duplicates.entries.joinToString("\n") { (resource, sources) ->
                "The Manifest fragment $resource is in ${sources.joinToString(" and ")}: a fragment is named after " +
                    "its module's project path, so these come from projects of one path in different builds. " +
                    "Rename one of the projects."
            }
        }
        return found.map { it.second }
    }

    /**
     * Fails when two owners of the [classpath] entries register one model provider class: a module's provider is named
     * after its module (`OrdersDomainModelProvider` of both `orders/domain` and `orders-domain`) in the package its
     * models share, so two modules of one package and one such name give one class, and `ServiceLoader` loads one of
     * them: the other module's models would not be bound. The build refuses them, naming both owners.
     */
    internal fun checkModelProviders(classpath: List<File>, owners: Map<String, String>) {
        val registered = classpath.flatMap { entry ->
            val owner = owners[entry.path] ?: entry.name
            ManifestJson.modelProviders(entry).map { it to owner }
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.distinct() }.filterValues { it.size > 1 }
        check(registered.isEmpty()) {
            registered.entries.joinToString("\n") { (provider, registrants) ->
                "The model provider $provider is registered by ${registrants.joinToString(" and ")}: each module's " +
                    "provider is named after its module in the package its models share, so one of them would not " +
                    "be bound. Move one module's models to another package, or rename one of the projects."
            }
        }
    }

    /**
     * The service that hosts the contexts of [fragments]: the one service the [contracts] of those contexts name
     * (`wow { service }` of their domain modules) and the module's own [own] (`wow { service }` of the service module,
     * for its own contexts), [defaultName] when none names one. A peer's contract, whose contexts have no fragment
     * here, names its own service and is not counted.
     *
     * @throws IllegalStateException when they name several services.
     */
    internal fun serviceOf(
        fragments: List<ManifestFragment>,
        contracts: List<ManifestFragment>,
        own: String?,
        defaultName: String,
    ): String {
        val hosted = fragments.flatMap { it.manifest.contexts }.map { it.name }.toSet()
        val services = contracts.filter { contract -> contract.manifest.contexts.any { it.name in hosted } }
            .mapNotNull { contract -> contract.manifest.service?.name?.let { it to contract.source } } +
            listOfNotNull(own?.let { it to "the service module's wow { service }" })
        val names = services.map { it.first }.distinct()
        check(names.size <= 1) {
            "The contracts of the service's contexts name different services: " +
                services.joinToString { (service, source) -> "$service ($source)" } +
                "; the contexts a service hosts name one service, in their modules' wow { service = \"…\" }."
        }
        return names.singleOrNull() ?: defaultName
    }

    /**
     * What the subscriptions of [manifest] send that no context will take, each by subscription and command, so the
     * build refuses it before a node does (`NodeChecks`):
     * - a command derived by its class's schema reference (`#/$defs/<binary name>`, one no module of its context
     *   decides) that no context of [manifest] or of the peer [contracts] decides; a system command is left out
     *   ([SystemCommandGroups.ALL]: the framework decides each, and the saga sends it through a command topic). Here
     *   the build is stricter than a node, which refuses such a command only when it has no command transport;
     * - a command called the same way, a system command called (by its name, its class, or the reference of its
     *   body's schema, which `$defs` keys by its name and an aggregate lists among its commands), and a command of the service's own context called (by its full
     *   name, or by the class one of its aggregates decides): a call goes to another context's gateway, which takes no system command,
     *   and a node refuses a call of a context it serves. Here too the build is stricter: it refuses a call of any of
     *   the service's contexts, where a node that serves only some of them would call another through its gateway.
     */
    internal fun untakenCommands(manifest: Manifest, contracts: List<Manifest>): List<UntakenCommand> {
        val decided = (listOf(manifest) + contracts).flatMap { it.contexts }.flatMap { it.aggregates }
            .flatMap { aggregate -> aggregate.commands.filterNot { it.mounted }.map { it.schema } }.toSet()
        val own = manifest.contexts.map { it.name }.toSet()
        // The class of each command one of the service's own aggregates decides, with its context (a system command an
        // aggregate lists is told as a system command's first).
        val ownSchemas = manifest.contexts.flatMap { context ->
            context.aggregates.flatMap { it.commands }.filterNot { it.mounted }.map { it.schema to context.name }
        }.toMap()
        val system = SystemCommandGroups.ALL.names + SystemCommandGroups.ALL.classes.map { Manifest.schemaRef(it.name) }
        val keyedByName = SystemCommandGroups.ALL.names.map(Manifest::schemaRef).toSet()
        fun undecided(command: String) = Manifest.isSchemaRef(command) && command !in decided && command !in system
        fun ownContextOf(call: String): String? =
            ownSchemas[call] ?: call.substringBefore('.').takeIf { !Manifest.isSchemaRef(call) && it in own }
        return manifest.contexts.flatMap { context ->
            context.subscriptions.flatMap { subscription ->
                val name = "${context.name}/${subscription.name}"
                val derived = subscription.derives.orEmpty().filter(::undecided).map {
                    UntakenCommand(name, called = false, Manifest.schemaKey(it), UntakenCommand.Kind.UNDECIDED)
                }
                val called = subscription.calls.orEmpty().mapNotNull { call ->
                    val command = if (Manifest.isSchemaRef(call)) Manifest.schemaKey(call) else call
                    val ownContext = ownContextOf(call)
                    when {
                        call in system || call in keyedByName ->
                            UntakenCommand(name, called = true, command, UntakenCommand.Kind.SYSTEM)
                        ownContext != null ->
                            UntakenCommand(name, called = true, command, UntakenCommand.Kind.OWN, ownContext)
                        undecided(call) -> UntakenCommand(name, called = true, command, UntakenCommand.Kind.UNDECIDED)
                        else -> null
                    }
                }
                derived + called
            }
        }
    }

    /** The failure of the [untaken] commands, one a line, then what to do for each kind among them, a line each. */
    private fun untakenProblem(untaken: List<UntakenCommand>): String {
        val kinds = untaken.map { it.kind }
        val hints = listOfNotNull(
            DERIVED_HINT.takeIf { untaken.any { !it.called } },
            CALLED_HINT.takeIf { untaken.any { it.called && it.kind == UntakenCommand.Kind.UNDECIDED } },
            OWN_HINT.takeIf { UntakenCommand.Kind.OWN in kinds },
            SYSTEM_HINT.takeIf { UntakenCommand.Kind.SYSTEM in kinds },
        )
        return "The Manifest's sagas send commands no context will take:\n" +
            untaken.joinToString("\n") { "- $it" } + "\n" + hints.joinToString("\n")
    }

    private const val DERIVED_HINT = "A derived command: depend on the api module of the context that decides it " +
        "(its jar carries the context's contract), or name a command of the service."

    private const val CALLED_HINT = "A called command no context decides: depend on the api module of the context " +
        "that decides it (its jar carries the context's contract)."

    private const val OWN_HINT = "A command of the service's own context: derive it, since a call goes to another " +
        "context's gateway."

    private const val SYSTEM_HINT = "A system command: derive it, since no context's gateway takes one; a derived one " +
        "goes through a command topic."

    /**
     * The peer contracts on [classpath], as the merge reads them ([ManifestJson.contract]); what one leaves out of a
     * newer Wow's was told when the Manifest was merged, and is not told again.
     */
    private fun peerContracts(classpath: List<File>): List<Manifest> =
        classpath.mapNotNull { entry -> ManifestJson.contract(entry) {}?.manifest }

    /**
     * The Manifest gate of the service [owner] (`project ':x'`, as a failure names it): compares the service's
     * [current] Manifest with its committed [baseline] ([ManifestCompatibility], [Baseline]) and writes the classified
     * changes to [report]. Fails when there is no baseline; when a change breaks the contract within the baseline's
     * compatibility line (the service's major version is the line's, and no pre-release keeps it open,
     * [Baseline.allowsBreaking]), listing each; and when the baseline is not the Manifest this build produces, its
     * version aside, or not of the service's major: every change is recorded, so the baseline's diff in review shows
     * what the clients will see. Each failure names [UPDATE_BASELINE_TASK]. Returns the number of additive changes.
     *
     * [classpath] is the class path the Manifest was merged from: its peer contracts name the commands the
     * subscriptions refer to ([peerContracts]), so that a peer's rename that keeps the old name as an alias, which a
     * baseline could not be recorded over within its line, is no change.
     */
    @JvmStatic
    fun checkCompatibility(
        baseline: File,
        current: File,
        report: File,
        owner: String,
        classpath: List<File> = emptyList(),
    ): Int {
        report.parentFile.mkdirs()
        val update = "$UPDATE_BASELINE_TASK of $owner"
        check(baseline.isFile) {
            "$owner has no Manifest baseline (${baseline.name}): run $update to record the Manifest this build " +
                "produces, review it and commit it."
        }
        val recorded = try {
            Baseline.read(baseline)
        } catch (unreadable: UnreadableBaselineException) {
            throw IllegalStateException(
                "$owner has an unreadable Manifest baseline (${baseline.name}): ${unreadable.reason}. " +
                    "Expected a valid Manifest baseline JSON object; fix or delete ${baseline.name} and run $update, " +
                    "or run $update with -P$ALLOW_BREAKING to record anew over it.",
                unreadable,
            )
        }
        val manifest = ManifestJson.read(current)
        val version = manifest.service?.version
        val built = Baseline.of(manifest, Baseline.majorOf(version) ?: recorded.line)
        val result = ManifestCompatibility.compare(
            recorded.manifest,
            built.manifest,
            peerContracts(classpath),
            baseline.name,
            current.name,
        )
        val allowed = Baseline.allowsBreaking(recorded.line, version)
        report.writeText(result.render() + lineOf(recorded.line, version, allowed))
        check(!result.failed || allowed) {
            breaks("The Manifest of $owner has", result.breaking, recorded.line, version) +
                "Keep the contract (keep the field optional, keep a renamed command's old name as an alias and an " +
                "event's name, add a new event beside the old one); a break needs the service's next major version, " +
                "then run $update."
        }
        check(recorded == built) {
            "The Manifest baseline of $owner does not record the Manifest this build produces " +
                "(${result.additive.size} additive change(s), ${result.breaking.size} breaking one(s) a new major or an " +
                "open pre-release allows; recorded on the line ${recorded.line ?: "(none)"}, built on " +
                "${built.line ?: "(none)"}; see ${report.name}): run $update, review the diff and commit it."
        }
        return result.additive.size
    }

    /**
     * Records the service's [manifest] as its [baseline], what [checkCompatibility] compares with: the Manifest without
     * its service's version, on the compatibility line of its major. Refuses to record a breaking change against the
     * existing baseline within its line ([Baseline.allowsBreaking]) unless [allowBreaking]
     * (`-Pwow.manifest.allowBreaking`), which [report] then records with the changes. [classpath] is the class path
     * the Manifest was merged from, read as [checkCompatibility] reads it.
     */
    @JvmStatic
    fun recordBaseline(
        manifest: File,
        baseline: File,
        allowBreaking: Boolean,
        report: File,
        owner: String,
        classpath: List<File> = emptyList(),
    ) {
        report.parentFile.mkdirs()
        val current = ManifestJson.read(manifest)
        val version = current.service?.version
        val (existing, unreadableReason) = readExistingBaseline(baseline, allowBreaking, owner)
        val recorded = Baseline.of(current, Baseline.majorOf(version) ?: existing?.line)
        val peers = peerContracts(classpath)
        val (result, malformedReason) = compareForRecord(existing, recorded, peers, baseline, manifest, allowBreaking)
        val replacedUnreadable = unreadableReason ?: malformedReason
        val within = result?.breaking.orEmpty().takeUnless { Baseline.allowsBreaking(existing?.line, version) }
        check(within.isNullOrEmpty() || allowBreaking) {
            breaks("$owner refuses to record", within.orEmpty(), existing?.line, version) +
                "Keep the contract, raise the service's major version, or, for a pre-release, record it with " +
                "-P$ALLOW_BREAKING."
        }
        recorded.write(baseline)
        report.writeText(
            "Recorded on the compatibility line ${recorded.line ?: "(none)"} (version ${version ?: "(none)"})\n" +
                result?.render().orEmpty() +
                replacedUnreadable?.let {
                    "With -P$ALLOW_BREAKING: replaced unreadable baseline ${baseline.name} ($it)\n"
                }.orEmpty() +
                within.orEmpty().takeIf { it.isNotEmpty() }
                    ?.let { "With -P$ALLOW_BREAKING: recorded ${it.size} breaking change(s) within the line\n" }
                    .orEmpty(),
        )
    }

    private fun readExistingBaseline(
        baseline: File,
        allowBreaking: Boolean,
        owner: String,
    ): Pair<Baseline?, String?> {
        if (!baseline.isFile) return null to null
        return try {
            Baseline.read(baseline) to null
        } catch (unreadable: UnreadableBaselineException) {
            if (!allowBreaking) {
                throw IllegalStateException(
                    "$owner cannot read its Manifest baseline (${baseline.name}): ${unreadable.reason}. " +
                        "Expected a valid Manifest baseline JSON object; fix or delete ${baseline.name}, or run " +
                        "with -P$ALLOW_BREAKING to record anew over it.",
                    unreadable,
                )
            }
            null to unreadable.reason
        }
    }

    private fun compareForRecord(
        existing: Baseline?,
        recorded: Baseline,
        peers: List<Manifest>,
        baseline: File,
        manifest: File,
        allowBreaking: Boolean,
    ): Pair<CompatibilityReport?, String?> {
        if (existing == null) return null to null
        return try {
            ManifestCompatibility.compare(existing.manifest, recorded.manifest, peers, baseline.name, manifest.name) to
                null
        } catch (malformed: MalformedSchemaException) {
            if (malformed.source != baseline.name) throw malformed
            if (!allowBreaking) {
                throw IllegalStateException(
                    "${malformed.message} Fix or delete ${baseline.name}, or run with -P$ALLOW_BREAKING to " +
                        "record anew over it.",
                    malformed,
                )
            }
            null to malformed.message
        }
    }

    /** The failure's lines of the [breaking] changes within the compatibility [line] of a service at [version]. */
    private fun breaks(lead: String, breaking: List<ManifestChange>, line: Int?, version: String?): String =
        "$lead ${breaking.size} breaking change(s) within its compatibility line ${line ?: "(none)"} " +
            "(version ${version ?: "(none)"}):\n" + breaking.joinToString("") { "  - ${it.path}: ${it.description}\n" }

    /** The report's line of the compatibility [line] of a service at [version], and whether it [allowed] a break. */
    private fun lineOf(line: Int?, version: String?, allowed: Boolean): String =
        "Compatibility line ${line ?: "(none)"}, version ${version ?: "(none)"}: " +
            (if (allowed) "breaking changes allowed (a later major, or an open pre-release)" else "breaking changes fail") +
            "\n"

    /** The Gradle property that lets [recordBaseline] record a break within its line, on any version. */
    const val ALLOW_BREAKING = "wow.manifest.allowBreaking"

    /**
     * Writes the peer contract of the domain module [module]'s completed [fragments] into [output]
     * ([PeerContracts.contractOf]), naming the [service] that hosts its contexts when given, and the package of its
     * contexts' generated code, its [contractPackage], into [packages] ([ContractPackages]); what the Gradle plugin's
     * `generateWowContract` does. A module with a context and no [contractPackage] fails, naming the line to add, and so
     * does one whose [contractPackage] is no Java package name. A context whose command or event classes are in an
     * entry of [unpaired] (a class path entry of a project that does not pair with the module, to that project's path)
     * fails, naming the line that pairs them: the contract would reach no api module, and no peer would see the context.
     * A stream declared to reveal its `DISPLAY` values that publishes none fails too ([RevealedDisplays]), and so does a
     * contract that holds a reference whose schema it does not ([SchemaReferences]).
     */
    @JvmStatic
    fun generateContract(
        fragments: List<File>,
        service: String?,
        contractPackage: String?,
        module: String,
        unpaired: Map<String, String>,
        output: File,
        packages: File,
    ) {
        val contract = PeerContracts.contractOf(fragments.sortedBy { it.name }.map(ManifestJson::read), service)
        val pkg = ContractPackages.of(contractPackage, contract.contexts, module)
        val owners = ClassPath(unpaired.keys.map(::File))
        val problems = contract.contexts.flatMap { context ->
            PeerContracts.classesOf(context).mapNotNull { binary ->
                owners.entryOf(binary)?.let { binary to unpaired.getValue(it.path) }
            }.groupBy({ it.second }, { it.first }).map { (api, classes) ->
                "context ${context.name} has its classes ${classes.sorted().joinToString()} in project '$api', which " +
                    "does not pair with project '$module': in $api's build file, apply id(\"$API_PLUGIN\") and add " +
                    "dependencies { wowContract(project(\"$module\")) }"
            }
        }
        check(problems.isEmpty()) {
            "The contract of project '$module' reaches no api module:\n" + problems.joinToString("\n") { "- $it" }
        }
        val revealing = RevealedDisplays.problems(contract)
        check(revealing.isEmpty()) {
            "The contract of project '$module' declares streams that reveal nothing:\n" +
                revealing.joinToString("\n") { "- $it" }
        }
        // Last, before it is written: what a module's configuration gets wrong is said first.
        SchemaReferences.check(contract, "The contract of project '$module'")
        ManifestJson.write(contract, output)
        ContractPackages.write(
            pkg?.let { value -> contract.contexts.associate { it.name to value } }.orEmpty(),
            packages
        )
    }

    /**
     * Writes the contract the api module [owner] carries, `META-INF/wow/contract.json` ([PeerContracts.RESOURCE])
     * under [output], which it clears first: of the [contracts] of the domain modules it declares (each named by
     * [owners], by its path), the contexts whose command and event classes are all in its [classes] directories
     * ([PeerContracts.assemble]); what the Gradle plugin's `assembleWowContract` does. A declared module of no context
     * (it compiles no model) fails, naming it. Returns whether the api module carries a contract: with no context of
     * its own, it carries none.
     */
    @JvmStatic
    fun assembleContract(
        contracts: List<File>,
        owners: Map<String, String>,
        classes: List<File>,
        owner: String,
        output: File,
    ): Boolean {
        output.deleteRecursively()
        val fragments = contracts.sorted().map { ManifestFragment(owners[it.path] ?: it.name, ManifestJson.read(it)) }
        val empty = fragments.filter { it.manifest.contexts.isEmpty() }
        check(empty.isEmpty()) {
            "$owner declares ${empty.joinToString(" and ") { it.source }} in wowContract, which compiles no model and " +
                "so has no contract: remove it from wowContract, or give it the aggregates whose contract this api " +
                "module carries."
        }
        val directories = classes.filter { it.isDirectory }
        val contract = PeerContracts.assemble(owner, fragments) { binary ->
            val path = binary.replace('.', '/') + ".class"
            directories.any { File(it, path).isFile }
        } ?: return false
        ManifestJson.write(contract, File(output, PeerContracts.RESOURCE))
        return true
    }

    /**
     * Writes the OpenAPI 3.1 document of the service's public routes ([ManifestOpenApi]) from its merged [manifest]
     * into [output]: what `GET /wow/openapi` serves, as far as the build knows it; what the Gradle plugin's
     * `generateWowOpenApi` does.
     */
    @JvmStatic
    fun generateOpenApi(manifest: File, output: File) {
        val document = ManifestOpenApi.write(ManifestJson.read(manifest))
        output.parentFile.mkdirs()
        output.writeText(ManifestJson.pretty(document) + "\n")
    }

    /**
     * Writes the values of the `wow-service` Helm chart that the build knows ([HelmValues]) into [output]: the name of
     * the service of its merged [manifest], the peers whose contracts are on its [classpath] (the contexts it does not
     * host, each with the service its contract names) and the route of its Manifest. What the Gradle plugin's
     * `generateWowHelmValues` does; a peer contract is read as [merge] reads it, told to [warn]. Returns the number of
     * peers.
     */
    @JvmStatic
    fun generateHelmValues(
        manifest: File,
        classpath: List<File>,
        output: File,
        warn: Consumer<String> = Consumer {},
    ): Int {
        val contracts = classpath.mapNotNull { ManifestJson.contract(it, warn::accept)?.manifest }
        val values = HelmValues.of(ManifestJson.read(manifest), contracts)
        output.parentFile.mkdirs()
        output.writeText(values.yaml())
        return values.peers.size
    }

    /**
     * Writes the Kotlin sources generated from the api module's [contracts] (none, or the one `assembleWowContract`
     * wrote) under [output], which it clears first ([ContractSources]): the `<Context>Contract`s, each in its context's
     * package in [contractPackages] (the files [ContractPackages] the domain modules wrote), and the views of the
     * states, which reference the classes of the [classpath] the code compiles against; with `wow-query-api` on
     * it, the query field constants of the states too. The views' binary names go to
     * [PeerContracts.STATE_VIEWS_RESOURCE] under [resources], which it clears first too, one a line, sorted; with no
     * view, no file. What the Gradle plugin's `generateWowContractSources` does. Returns the number of sources written.
     */
    @JvmStatic
    fun generateContractSources(
        contracts: List<File>,
        contractPackages: List<File>,
        classpath: List<File>,
        output: File,
        resources: File,
    ): Int {
        output.deleteRecursively()
        resources.deleteRecursively()
        val classes = ClassPath(classpath)
        val queryFields = QUERY_FIELD in classes
        val packages = ContractPackages.read(contractPackages)
        val read = contracts.filter { it.isFile }.map(ManifestJson::read)
        val sources = read.flatMap {
            ContractSources.of(it, packages, queryFields) { binary -> binary in classes }
        }
        sources.forEach { source ->
            File(output, source.path).apply { parentFile.mkdirs() }.writeText(source.text)
        }
        val views = read.flatMap { ContractSources.viewsOf(it, packages) }.sorted()
        if (views.isNotEmpty()) {
            File(resources, PeerContracts.STATE_VIEWS_RESOURCE).apply { parentFile.mkdirs() }
                .writeText(views.joinToString("\n", postfix = "\n"))
        }
        return sources.size
    }

    /** The class of `wow-query-api` whose constants the generated query fields are. */
    private const val QUERY_FIELD = "me.ahoo.wow.api.query.QueryField"

    private const val UPDATE_BASELINE_TASK = "updateWowManifestBaseline"

    /** The plugin id of an api module, which a domain module's contract pairs with. */
    private const val API_PLUGIN = "me.ahoo.wow.api"
}

/**
 * A command the [subscription] (`context/processor.function`) derives, or [called] calls, that no context will take
 * ([ManifestTools.untakenCommands]): [command] by its full name, its system name or the binary name of its class, and
 * why ([kind]); [context] is the service's own context a call of [Kind.OWN] names.
 */
internal data class UntakenCommand(
    val subscription: String,
    val called: Boolean,
    val command: String,
    val kind: Kind,
    val context: String? = null,
) {
    /** Why no context takes the command as it is sent. */
    enum class Kind {
        /** No context of the service or of its peers decides it. */
        UNDECIDED,

        /** A system command, which no context's gateway takes. */
        SYSTEM,

        /** A command of the service's own context, which a call does not reach. */
        OWN,
    }

    override fun toString(): String = "$subscription ${if (called) "calls" else "derives"} $command" + when (kind) {
        Kind.UNDECIDED -> ""
        Kind.SYSTEM -> ", a system command"
        Kind.OWN -> ", a command of the service's own context $context"
    }
}
