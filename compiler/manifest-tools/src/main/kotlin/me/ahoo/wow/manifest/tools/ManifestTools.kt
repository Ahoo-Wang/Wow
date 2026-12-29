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
import me.ahoo.wow.manifest.SchemaDialect
import me.ahoo.wow.manifest.ServiceBuild
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.tools.codegen.ClassPath
import me.ahoo.wow.manifest.tools.codegen.ContractPackages
import me.ahoo.wow.manifest.tools.codegen.ContractSources
import me.ahoo.wow.manifest.tools.codegen.FrameworkText
import me.ahoo.wow.manifest.tools.codegen.HelmValues
import me.ahoo.wow.manifest.tools.codegen.UntakenCommand
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.compat.BaselineDifferences
import me.ahoo.wow.manifest.tools.compat.BaselineGate
import me.ahoo.wow.manifest.tools.compat.SchemaReferences
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.probe.UnprobedClasses
import me.ahoo.wow.manifest.tools.schema.RevealedDisplays
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.SchemaOverrideResources
import me.ahoo.wow.manifest.tools.schema.StateQueryFields
import me.ahoo.wow.openapi.ManifestOpenApi
import me.ahoo.wow.spi.SystemCommandGroups
import java.io.File
import java.util.function.Consumer

/**
 * What the plugin's workers run: the plugin resolves these tools (Jackson, the kernel, schema generation) into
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
     * from this object's class loader, the worker's, which holds the module's classes. A completed fragment holding a
     * schema outside [SchemaDialect], a reference whose schema it lacks ([SchemaReferences]), or a state whose query
     * constants name a path its schema does not hold ([StateQueryFields]) fails, naming it. A state's class the
     * snapshot probes cannot round-trip ([UnprobedClasses]), Kotlin `internal` properties mangled by Jackson
     * ([InternalSerializedProperties]), and unapplied [schemaOverrides] are told to [warn].
     */
    @JvmStatic
    fun completeFragment(
        fragment: File,
        output: File,
        schemaOverrides: Map<String, String>,
        warn: Consumer<String> = Consumer {},
    ) = completeFragment(fragment, output, schemaOverrides, warn) { introspector, read -> introspector.complete(read) }

    internal fun completeFragment(
        fragment: File,
        output: File,
        schemaOverrides: Map<String, String>,
        warn: Consumer<String>,
        complete: (SchemaIntrospector, Manifest) -> Manifest,
    ) {
        // One run: its checks share one walk of each payload's model, which the run drops at its end.
        val models = WrittenModels()
        val introspector =
            SchemaIntrospector(ManifestTools::class.java.classLoader, schemaOverrides, models, warn::accept)
        val completed = complete(introspector, ManifestJson.read(fragment))
        val dialectProblems = SchemaDialect.problems(completed)
        check(dialectProblems.isEmpty()) {
            "The completed fragment ${fragment.name} holds schemas outside Wow's schema dialect:\n" +
                dialectProblems.joinToString("\n") { "- $it" }
        }
        SchemaReferences.check(completed, "The completed fragment ${fragment.name}")
        val unqueryable = StateQueryFields.problems(completed, ManifestTools::class.java.classLoader)
        check(unqueryable.isEmpty()) { StateQueryFields.problem(unqueryable) }
        ManifestJson.write(completed, output)
    }

    /**
     * Assembles the fragments in [classpath] into [output] as a node does at startup ([ManifestAssembly]), naming each
     * by [owners] and the service by [serviceOf]. Fails on schemas outside [SchemaDialect], duplicate fragment names
     * ([fragmentsOf]), contract/class mismatches ([ContractClasses]), dangling schema refs ([SchemaReferences]),
     * conflicts, unknown peer event sources ([PeerSources]), or untaken saga commands ([untakenCommands]). Peer
     * contracts from a newer minor warn on unknown enum values or `x-wow-*` keywords ([ManifestJson.contract]).
     * Returns the number of fragments merged.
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
        fragments.forEach { SchemaReferences.check(it.manifest, "The fragment ${it.source}") }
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

    /** Fragments of [classpath] named by [owners] and resource; fails when two entries share one fragment name. */
    internal fun fragmentsOf(classpath: List<File>, owners: Map<String, String>): List<ManifestFragment> {
        val found = classpath.flatMap { entry ->
            val owner = owners[entry.path] ?: entry.name
            val entryFragments = try {
                ManifestJson.fragments(entry)
            } catch (invalid: IllegalArgumentException) {
                throw IllegalArgumentException("$owner: ${invalid.message}", invalid)
            }
            entryFragments.map { fragment ->
                val resource = ManifestJson.resourceOf(fragment.source)
                resource to ManifestFragment("$owner $resource", fragment.manifest)
            }
        }
        val duplicates = found.groupBy({ it.first }, { it.second.source.substringBeforeLast(' ') })
            .filterValues { it.size > 1 }
        check(duplicates.isEmpty()) {
            duplicates.entries.joinToString("\n") { (resource, sources) ->
                "The Manifest fragment $resource is in ${sources.joinToString(" and ")}: a fragment is named after " +
                    "its bounded context and module project path. Keep one version of the module, give one its own " +
                    "bounded context, or rename one of the projects if it only adds service routes."
            }
        }
        return found.map { it.second }
    }

    /**
     * Fails when two owners of the [classpath] entries register one model provider class: a module's provider is named
     * after its bounded context and module (`Shop2DomainModelProvider` of `shop-2` + `:domain` and `shop2` + `:domain`)
     * in its models' package, so `ServiceLoader` would load only one and leave the other unbound; both owners are named.
     */
    internal fun checkModelProviders(classpath: List<File>, owners: Map<String, String>) {
        val registered = classpath.flatMap { entry ->
            val owner = owners[entry.path] ?: entry.name
            ManifestJson.modelProviders(entry).map { it to owner }
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.distinct() }.filterValues { it.size > 1 }
        check(registered.isEmpty()) {
            registered.entries.joinToString("\n") { (provider, registrants) ->
                "The model provider $provider is registered by ${registrants.joinToString(" and ")}: each module's " +
                    "provider is named after its bounded context and module in the package its models share, so one " +
                    "of them would not be bound. Move one module's models to another package, change one context's " +
                    "name, or rename one of the projects."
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
        val resolver = CommandRefResolver(manifest, contracts)
        return manifest.contexts.flatMap { context ->
            context.subscriptions.flatMap { subscription ->
                resolver.untakenOf("${context.name}/${subscription.name}", subscription)
            }
        }
    }

    private class CommandRefResolver(
        private val manifest: Manifest,
        contracts: List<Manifest>,
    ) {
        private val decided: Set<String> = (listOf(manifest) + contracts).flatMap { doc ->
            doc.contexts.flatMap { it.aggregates }
                .flatMap { aggregate -> aggregate.commands.filterNot { it.mounted } }
                .mapNotNull { doc.schemas.classNameAt(it.schema) }
        }.toSet()
        private val own: Set<String> = manifest.contexts.map { it.name }.toSet()

        // The class of each command one of the service's own aggregates decides, with its context (a system command an
        // aggregate lists is told as a system command's first).
        private val ownClasses: Map<String, String> = manifest.contexts.flatMap { context ->
            context.aggregates.flatMap { it.commands }.filterNot { it.mounted }
                .mapNotNull { manifest.schemas.classNameAt(it.schema)?.let { binary -> binary to context.name } }
        }.toMap()
        private val systemNames: Set<String> = SystemCommandGroups.ALL.names
        private val systemClasses: Set<String> = SystemCommandGroups.ALL.classes.mapTo(HashSet()) { it.name }
        private val keyedByName: Set<String> = systemNames.map(Manifest::schemaRef).toSet()

        private fun isSystem(ref: String): Boolean =
            ref in systemNames || ref in keyedByName || manifest.schemas.classNameAt(ref) in systemClasses

        private fun undecided(command: String): Boolean = Manifest.isSchemaRef(command) && !isSystem(command) &&
            (manifest.schemas.classNameAt(command)?.let { it !in decided } ?: true)

        private fun ownContextOf(call: String): String? =
            manifest.schemas.classNameAt(call)?.let(ownClasses::get)
                ?: call.substringBefore('.').takeIf { !Manifest.isSchemaRef(call) && it in own }

        private fun display(ref: String): String =
            if (Manifest.isSchemaRef(ref)) manifest.schemas.classNameAt(ref) ?: Manifest.schemaKey(ref) else ref

        fun untakenOf(name: String, subscription: SubscriptionManifest): List<UntakenCommand> {
            val derived = subscription.derives.orEmpty().filter(::undecided).map {
                UntakenCommand(name, called = false, display(it), UntakenCommand.Kind.UNDECIDED)
            }
            val called = subscription.calls.orEmpty().mapNotNull { call ->
                val command = display(call)
                val ownContext = ownContextOf(call)
                when {
                    isSystem(call) -> UntakenCommand(name, called = true, command, UntakenCommand.Kind.SYSTEM)
                    ownContext != null -> UntakenCommand(
                        name,
                        called = true,
                        command,
                        UntakenCommand.Kind.OWN,
                        ownContext,
                    )
                    undecided(call) -> UntakenCommand(name, called = true, command, UntakenCommand.Kind.UNDECIDED)
                    else -> null
                }
            }
            return derived + called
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
     * The Manifest gate of the service [owner] (`project ':x'`, as a failure names it): compares the service's
     * [current] Manifest with its committed [baseline] ([ManifestCompatibility], [Baseline]) and writes the classified
     * changes to [report]. Fails when there is no baseline; when the baseline was recorded by another schema generator
     * revision ([Baseline.generatorRevision] != [SchemaIntrospector.REVISION], #8551), reporting that mismatch instead
     * of a list of breaks; when a change leaves the service's own stored history unreadable ([ChangeKind.UNREADABLE]),
     * on every line and version, since no version reads it again (#8431); when a change breaks the contract within the
     * baseline's compatibility line (the service's major version is the line's, and no pre-release keeps it open,
     * [Baseline.allowsBreaking]), listing each; and when the baseline is not the Manifest this build produces, its
     * version aside, or not of the service's major: every change is recorded, so the baseline's diff in review shows
     * what the clients will see. That last failure names the paths of the baseline its record would rewrite, whether or
     * not a classified change explains them ([BaselineDifferences], #9029), and [report] lists every one of them. Any
     * failing check also prints warned notices ([ManifestChange.isWarned], such as snapshot rewrites, earlier-generator
     * aliases, scheduled commands gaining a field (#10339), and events-query fields lost on an event's first revision
     * raise past 1 (#10390)) under `Warnings:` when not already listed as blocking. The
     * framework's own text ([FrameworkText]: its error codes' descriptions and retry advice, the words of its `wow.*`
     * schemas) is left out of that equality: a baseline that differs in it alone passes, and [report]
     * lists those paths, which the next record rewrites. Each failure names `updateWowManifestBaseline`: an unreadable change's names first
     * what keeps the history readable, then [DISCARD_HISTORY] for a service that gives that history up. Returns the
     * number of additive changes.
     *
     * [classpath] is the class path the Manifest was merged from: its peer contracts, as the merge reads them, name the
     * commands the subscriptions refer to, so that a peer's rename that keeps the old name as an alias, which a
     * baseline could not be recorded over within its line, is no change. [BaselineGate] runs it.
     */
    @JvmStatic
    fun checkCompatibility(
        baseline: File,
        current: File,
        report: File,
        owner: String,
        classpath: List<File> = emptyList(),
    ): Int =
        BaselineGate.gate(baseline, current, report, owner, classpath)

    /**
     * Records the service's [manifest] as its [baseline], what [checkCompatibility] compares with: the Manifest without
     * its service's version, on the compatibility line of its major and with [SchemaIntrospector.REVISION]. When the
     * existing baseline was recorded by another schema generator revision, re-records it comparing what goes by name
     * with the earlier revision's, and its `$defs` schemas where it only said less ([Baseline.isCompared]), refusing as
     * below, and tells [warn] and [report]. Refuses to
     * record a breaking change against the existing baseline within its line ([Baseline.allowsBreaking]) unless
     * [allowBreaking] (`-Pwow.manifest.allowBreaking`), which [report] then records with the changes. Refuses to
     * record a change that leaves the service's own stored history
     * unreadable ([ChangeKind.UNREADABLE]), on any version, unless [discardHistory] (`-Pwow.manifest.discardHistory`),
     * the person's word that that history is given up (#8431): each one it records is told to [warn], by its path, and
     * to [report]. Neither flag stands for the other, and neither records a change to what a stored event reads at its
     * revision, or a command that timers hold (#10338). [warn] is also told of each state field added, renamed or
     * narrowed from `null` that stored snapshots stay behind on, with the state revision that has them written again
     * (#10332, #10798), of a snapshotted state whose fingerprint moved at an unchanged state revision, with the next
     * one, where no field-level change already names it, of each field added to a command the current build schedules
     * that an earlier node leaves out until the rollout finishes (#10339), of each stored name that an earlier
     * generator's baseline does not say was read by `@JsonAlias` already (#10338), and of the events-query body fields
     * and sharing events affected when an event first raises its revision past 1 (#10390). [BaselineGate] runs it.
     * [classpath] is the class path the Manifest was merged from, read as [checkCompatibility] reads it.
     */
    @JvmStatic
    fun recordBaseline(
        manifest: File,
        baseline: File,
        allowBreaking: Boolean,
        report: File,
        owner: String,
        classpath: List<File> = emptyList(),
        discardHistory: Boolean = false,
        warn: Consumer<String> = Consumer {},
    ) =
        BaselineGate.record(manifest, baseline, allowBreaking, report, owner, classpath, discardHistory, warn)

    /** The Gradle property that lets [recordBaseline] record a break within its line, on any version. */
    const val ALLOW_BREAKING = "wow.manifest.allowBreaking"

    /**
     * The Gradle property that lets [recordBaseline] record a change that leaves the service's own stored history
     * unreadable: the person's word that that history is given up: no store holds it, or the service no longer reads it (#8431).
     */
    const val DISCARD_HISTORY = "wow.manifest.discardHistory"

    /**
     * Writes the peer contract of the domain module [module]'s completed [fragments] into [output]
     * ([PeerContracts.contractOf]), naming the [service] that hosts its contexts when given, and the package of its
     * contexts' generated code, its [contractPackage], into [packages] ([ContractPackages]); what the Gradle plugin's
     * `generateWowContract` does. Subscription command references are resolved to their wire names through the module's
     * own contexts, [SystemCommandGroups.SENT_BY_A_SAGA] and the peer contracts found on [classpath] (read leniently
     * as [merge] reads them, telling [warn]), excluding contexts [fragments] declare themselves (#9260). A module with
     * a context and no [contractPackage] fails, naming the line to add, and so does one whose [contractPackage] is no
     * Java package name. A context whose command or event classes are in an entry of [unpaired] (a class path entry of
     * a project that does not pair with the module, to that project's path) fails, naming the line that pairs them: the
     * contract would reach no api module, and no peer would see the context. A stream declared to reveal its `DISPLAY`
     * values that publishes none fails too ([RevealedDisplays]), and so does a contract that holds a reference whose
     * schema it does not ([SchemaReferences]).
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
        classpath: List<File> = emptyList(),
        warn: Consumer<String> = Consumer {},
    ) {
        val read = fragments.sortedBy { it.name }.map(ManifestJson::read)
        val served = read.flatMap { it.contexts }.map { it.name }
        val peers = PeerContracts.outside(
            served,
            classpath.mapNotNull { entry -> ManifestJson.contract(entry, warn::accept) },
        ).map { it.manifest }
        val contract = PeerContracts.contractOf(
            read,
            service,
            peers = peers,
            systemCommands = SystemCommandGroups.SENT_BY_A_SAGA.namesByClass,
        )
        val pkg = ContractPackages.of(contractPackage, contract.contexts, contract.defs, module)
        val owners = ClassPath(unpaired.keys.map(::File))
        val problems = contract.contexts.flatMap { context ->
            PeerContracts.classesOf(context, contract.schemas).mapNotNull { binary ->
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
        val contract = PeerContracts.assemble(
            owner,
            fragments,
            SystemCommandGroups.SENT_BY_A_SAGA.namesByClass,
        ) { binary ->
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
     * [PeerContracts.STATE_VIEWS_RESOURCE] under [resources], which it clears first too, after the format's mark, one a
     * line, sorted; with no view, no file. What the Gradle plugin's `generateWowContractSources` does. Returns the number of sources written.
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
                .writeText((listOf(PeerContracts.STATE_VIEWS_MARK) + views).joinToString("\n", postfix = "\n"))
        }
        return sources.size
    }

    /** The class of `wow-query-api` whose constants the generated query fields are. */
    private const val QUERY_FIELD = "me.ahoo.wow.api.query.QueryField"

    /** The plugin id of an api module, which a domain module's contract pairs with. */
    private const val API_PLUGIN = "me.ahoo.wow.api"
}
