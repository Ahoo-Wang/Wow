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

package me.ahoo.wow.architecture

import me.ahoo.wow.architecture.ArchitectureRules.API
import me.ahoo.wow.architecture.ArchitectureRules.CLIENT
import me.ahoo.wow.architecture.ArchitectureRules.COCACHE
import me.ahoo.wow.architecture.ArchitectureRules.COMPILER
import me.ahoo.wow.architecture.ArchitectureRules.COSEC
import me.ahoo.wow.architecture.ArchitectureRules.COSID
import me.ahoo.wow.architecture.ArchitectureRules.ELASTICSEARCH
import me.ahoo.wow.architecture.ArchitectureRules.HTTP
import me.ahoo.wow.architecture.ArchitectureRules.KAFKA
import me.ahoo.wow.architecture.ArchitectureRules.KERNEL
import me.ahoo.wow.architecture.ArchitectureRules.MANIFEST
import me.ahoo.wow.architecture.ArchitectureRules.MIGRATE_DATA
import me.ahoo.wow.architecture.ArchitectureRules.MODULES
import me.ahoo.wow.architecture.ArchitectureRules.MONGO
import me.ahoo.wow.architecture.ArchitectureRules.OBSERVABILITY
import me.ahoo.wow.architecture.ArchitectureRules.OPENAPI
import me.ahoo.wow.architecture.ArchitectureRules.POSTGRES
import me.ahoo.wow.architecture.ArchitectureRules.QUERY
import me.ahoo.wow.architecture.ArchitectureRules.QUERY_API
import me.ahoo.wow.architecture.ArchitectureRules.QUERY_TCK
import me.ahoo.wow.architecture.ArchitectureRules.REACTOR
import me.ahoo.wow.architecture.ArchitectureRules.RUNTIME
import me.ahoo.wow.architecture.ArchitectureRules.SPI
import me.ahoo.wow.architecture.ArchitectureRules.SPRING_BOOT
import me.ahoo.wow.architecture.ArchitectureRules.SPRING_CLOUD
import me.ahoo.wow.architecture.ArchitectureRules.TCK
import me.ahoo.wow.architecture.ArchitectureRules.TEST_DSL
import java.io.File

/**
 * The rules that keep the public surface what Wow promises: what the ABI dumps (`<module>/api/<module>.api`) may hold,
 * and the modules that keep no dump.
 */
object SurfaceRules {
    /**
     * The modules whose ABI holds no data class (decisions D216, D227, D228): a type users, backends or Wow's tools
     * construct may gain fields within a format (D59), and a data class's `copy` and `componentN` change their
     * signatures when it does. Every other module's dump is held to the same rule through [DATA_CLASS_EXCEPTIONS].
     */
    val PLAIN_CLASS_MODULES: List<WowProject> = listOf(API, SPI, MANIFEST, QUERY_API)

    /** The wire types of the analytics catalog's publication feed, which the catalog writes and its nodes read. */
    private val PUBLICATION_FEED = listOf(
        "Publication",
        "PublicationAccessSource",
        "PublicationEnumValue",
        "PublicationFeed",
        "PublicationField",
        "PublicationMetric",
        "PublicationMetricFilter",
        "PublicationSchema",
        "PublicationScope",
        "PublicationSemantic",
        "PublicationSensitivity",
        "PublicationStorage",
    ).map { "me/ahoo/wow/analytics/catalog/client/$it" }

    /**
     * The data classes the ABI dumps may keep, by their JVM names, each with why: closed value types, whose fields are
     * their identity, so a new field would make another type; and the messages of the analytics catalog's publication
     * feed. The platform contexts' own messages need no entry: their API modules are not published and keep no dump.
     */
    val DATA_CLASS_EXCEPTIONS: Map<String, String> = mapOf(
        "me/ahoo/wow/api/aggregate/AggregateType" to "an aggregate's identity: its context and name",
        "me/ahoo/wow/api/aggregate/AggregateRef" to "an aggregate instance's identity: its type, tenant and id",
        "me/ahoo/wow/api/aggregate/Scope" to "the owner and space dimensions of authorization (D56, D189)",
        "me/ahoo/wow/api/decide/Causation" to "the causal link of a command: its correlation and causation ids",
        "me/ahoo/wow/spi/log/LogPosition" to "a position in the log: a partition and a sequence",
    ) + PUBLICATION_FEED.associateWith { "a message of the analytics catalog's publication feed, read by name" }

    private val ABI_CLASS = Regex("""^public (?:final |abstract |open |sealed )*class ([\w/$]+)""")
    private val DATA_CLASS_MEMBER = Regex("""\bfun (?:copy|copy\${'$'}default|component\d+) \(""")

    /**
     * The `copy` and `componentN` members of every module's ABI dump outside [DATA_CLASS_EXCEPTIONS],
     * as `dump: class: member`, and each exception the dumps no longer have a data class for (a stale entry).
     */
    fun dataClassMembers(repositoryRoot: File): List<String> {
        val dataClasses = mutableSetOf<String>()
        val violations = MODULES.flatMap { module ->
            val dump = File(repositoryRoot, "${module.dir}/api/${module.name}.api")
            if (!dump.isFile) return@flatMap emptyList()
            var owner = ""
            dump.readLines().mapNotNull { line ->
                ABI_CLASS.find(line)?.let { owner = it.groupValues[1] }
                if (DATA_CLASS_MEMBER.containsMatchIn(line)) {
                    dataClasses += owner
                    if (owner in DATA_CLASS_EXCEPTIONS) null else "${module.dir}/api/${module.name}.api: $owner: ${line.trim()}"
                } else {
                    null
                }
            }
        }
        return violations + (DATA_CLASS_EXCEPTIONS.keys - dataClasses).map { "stale exception: $it" }
    }

    private val ABI_ANY_CLASS = Regex("""^public [^{]*?\bclass ([\w/$]+)""")

    /**
     * The nested classes the ABI dumps of [MODULES] keep while their outer class is left out (finding R5.A-7): an
     * `@InternalWowApi` outer class does not hide its nested classes or its companion, which then freeze into the
     * dump on their own, so each one is marked too. As `dump: Outer$Nested`.
     */
    fun hiddenOuterViolations(repositoryRoot: File): List<String> = MODULES.flatMap { module ->
        val dump = File(repositoryRoot, "${module.dir}/api/${module.name}.api")
        if (!dump.isFile) return@flatMap emptyList()
        val classes = dump.readLines().mapNotNull { ABI_ANY_CLASS.find(it)?.groupValues?.get(1) }.toSet()
        classes.filter { '$' in it && it.substringBeforeLast('$') !in classes }.sorted()
            .map { "${module.dir}/api/${module.name}.api: $it" }
    }

    private val TOP_LEVEL_DECLARATION =
        Regex(
            """^(?:(?:data|sealed|enum|abstract|open|inline|suspend|const|value|annotation|fun) )*(?:class|interface|object|fun|val|var|typealias)\b"""
        )

    /**
     * The top-level declarations of `:migrate-data` that are not `internal` or `private`, but its entry point `main`
     * (finding R5.C-6): the tool is published to run, its contract is its arguments and configuration, so none of its
     * JVM signatures is a promise. As `file:line: declaration`.
     */
    fun migrateDataPublicDeclarations(repositoryRoot: File): List<String> {
        val root = File(repositoryRoot, "${MIGRATE_DATA.dir}/src/main/kotlin")
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                if (TOP_LEVEL_DECLARATION.containsMatchIn(line) && !line.startsWith("fun main(")) {
                    "${file.relativeTo(repositoryRoot).invariantSeparatorsPath}:${index + 1}: ${line.trim()}"
                } else {
                    null
                }
            }
        }.toList()
    }

    /**
     * The `me/ahoo/wow` types an ABI dump of [MODULES] names in a public signature while no dump declares them, each
     * with the change that removes it. A dump leaves out every `@InternalWowApi` declaration, so such a type is one a
     * third party cannot use without opting in to Wow's internals. A fix removes its entry: an entry no dump still
     * names this way is stale and fails the rule.
     */
    val ABI_CLOSURE_ALLOWED: Map<String, String> = emptyMap()

    private val ABI_REFERENCE = Regex("""me/ahoo/wow/[\w/$]+""")

    private val ABI_SYNTHETIC = Regex("""^\s+public (?:static )?synthetic """)

    /** A class an ABI dump declares, a protected one (a spec's protected companion) included. */
    private val ABI_DECLARED_CLASS = Regex("""^(?:public|protected) [^{]*?\bclass ([\w/$]+)""")

    private fun declaredClass(line: String): String? = ABI_DECLARED_CLASS.find(line)?.groupValues?.get(1)

    /**
     * The public signatures of the ABI dumps of [MODULES] that name a `me/ahoo/wow` type no dump declares, outside
     * [allowed] ([ABI_CLOSURE_ALLOWED]), as `dump: class: type`, and each allowed type no dump names that way any more
     * (a stale entry): the public API is closed when every type it names is public too.
     *
     * Two kinds of line are read apart. A synthetic default-arguments bridge is skipped: it mirrors a declaration the
     * dump lists too, or an internal constructor no other module can call, so it promises nothing of its own. A
     * protected class counts as declared, as a spec's protected companion is: a subclass reaches it.
     */
    fun abiClosureViolations(
        repositoryRoot: File,
        allowed: Map<String, String> = ABI_CLOSURE_ALLOWED,
    ): List<String> {
        val dumps = MODULES.map { "${it.dir}/api/${it.name}.api" to File(repositoryRoot, "${it.dir}/api/${it.name}.api") }
            .filter { (_, dump) -> dump.isFile }
            .map { (path, dump) -> path to dump.readLines() }
        val declared = dumps.flatMap { (_, lines) -> lines.mapNotNull(::declaredClass) }.toSet()
        val leaked = mutableSetOf<String>()
        val violations = dumps.flatMap { (path, lines) ->
            var owner = ""
            lines.flatMap { line ->
                declaredClass(line)?.let { owner = it }
                // A synthetic default-arguments bridge mirrors a declaration the dump also lists, or one no other
                // module can call (an internal constructor's): it promises nothing of its own.
                if (ABI_SYNTHETIC.containsMatchIn(line)) return@flatMap emptyList()
                ABI_REFERENCE.findAll(line).map { it.value }.filter { it !in declared }.map { owner to it }.toList()
            }.distinct().onEach { (_, type) -> leaked += type }
                .filter { (_, type) -> type !in allowed }
                .map { (owner, type) -> "$path: $owner: $type" }
        }
        return violations + (allowed.keys - leaked).map { "stale entry: $it" }
    }

    private val ANY_OPT_IN = Regex("""\b(?:OptIn|optIn)\b""")

    /**
     * The lines of the third-party store (`test/spi-consumer`) that opt in to anything, its tests included: it proves
     * that a backend is written on Wow's public, stable API alone, so neither its build nor any source opts in. A
     * fixture it needs from Wow's internals is the TCK's to give (as `QueryBackendSpec.indexPlan` gives a plan).
     */
    fun spiConsumerOptIns(repositoryRoot: File): List<String> {
        val root = File(repositoryRoot, "test/spi-consumer")
        return root.walkTopDown()
            .onEnter { it.name != "build" }
            .filter { it.isFile && (it.extension == "kt" || it.name == "build.gradle.kts") }
            .sortedBy { it.path }
            .flatMap { file ->
                val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
                file.readLines().mapIndexedNotNull { index, line ->
                    if (ANY_OPT_IN.containsMatchIn(line)) "$path:${index + 1}: ${line.trim()}" else null
                }
            }.toList()
    }

    /**
     * The classes of `:spi`'s ABI dump that may keep a public constructor, each with why. Any other final class of the
     * SPI but an exception is a value a provider receives or returns: its constructor is internal to Wow and it is
     * built with `of`, so a field can be added without breaking a backend (D216).
     */
    val SPI_PUBLIC_CONSTRUCTORS: Map<String, String> = mapOf(
        "me/ahoo/wow/spi/log/LogPosition" to "a position is its partition and sequence, a closed value",
        "me/ahoo/wow/spi/schema/EnsuredOnce" to "a helper a store creates for its structures, not a value",
    )

    private val SPI_CLASS = Regex("""^public final class ([\w/$]+)(?: : ([^{]*))?\s*\{""")
    private val SPI_CONSTRUCTOR = Regex("""^\s+public fun <init> """)

    /**
     * The final classes of `:spi`'s ABI dump with a public constructor, but the exceptions and
     * [SPI_PUBLIC_CONSTRUCTORS], and each allowed class that has none any more (a stale entry).
     */
    fun spiPublicConstructors(repositoryRoot: File): List<String> {
        val dump = File(repositoryRoot, "${SPI.dir}/api/${SPI.name}.api").takeIf { it.isFile } ?: return emptyList()
        var owner: String? = null
        val constructed = mutableSetOf<String>()
        dump.readLines().forEach { line ->
            val match = SPI_CLASS.find(line)
            when {
                match != null -> {
                    val exception = match.groupValues[1].endsWith("Exception") || "Exception" in match.groupValues[2]
                    owner = match.groupValues[1].takeUnless { exception }
                }
                line.startsWith("public ") -> owner = null
                SPI_CONSTRUCTOR.containsMatchIn(line) -> owner?.let(constructed::add)
            }
        }
        return (constructed - SPI_PUBLIC_CONSTRUCTORS.keys).sorted() +
            (SPI_PUBLIC_CONSTRUCTORS.keys - constructed).map { "stale entry: $it" }
    }

    /**
     * The application API the leveled modules keep public without a level, each with why an application or generated
     * domain code uses it: every other public declaration of [LEVELED] carries one (D483 ⑫).
     */
    val APPLICATION_API: Map<String, String> = mapOf(
        "me.ahoo.wow.spi.auth.Authorization" to
            "what a CommandAuthorizer, ServiceRouteAuthorizer or ReadAuthorizer answers",
        "me.ahoo.wow.spi.json.WowJson" to "the JSON an application reads records with (guide/queries.md)",
        "me.ahoo.wow.query.policy.ReadAuthorizer" to "a bean the application gives (guide/spring-boot.md)",
        "me.ahoo.wow.query.policy.ReadAction" to "what a ReadAuthorizer is asked",
        "me.ahoo.wow.query.filter.QueryType" to "the operation a ReadAction names",
        "me.ahoo.wow.query.QueryEntry" to "the entry a ReadAction names",
        "me.ahoo.wow.query.schema.QueryModel" to "the model a ReadAction names",
        "me.ahoo.wow.query.schema.QueryModelRef" to "the aggregate or dataset target a ReadAction names",
        "me.ahoo.wow.query.schema.MaskStrategyResolver" to "a bean the application gives (guide/spring-boot.md)",
        "me.ahoo.wow.query.schema.QueryMask" to "what a MaskStrategyResolver resolves",
        "me.ahoo.wow.query.cache.QueryCountCache" to "a bean the application gives (guide/spring-boot.md)",
        "me.ahoo.wow.query.cache.QueryCountCacheOptions" to "the bounds a QueryCountCache is built with",
        "me.ahoo.wow.query.cache.SnapshotWriteCheckpoint" to "the checkpoint a QueryCountCache is built with",
        "me.ahoo.wow.query.read.QueryNotServedException" to "what an in-process read of a model not served throws",
        "me.ahoo.wow.query.dataset.DatasetJoinAccessMode" to "per-join access mode declared on a dataset source",
        "me.ahoo.wow.query.dataset.DatasetAccessSourceRole" to "role of an access source declared on a dataset",
        "me.ahoo.wow.query.dataset.QueryDatasetAccessSource" to
            "source aggregate binding governing a dataset's row and column access",
        "me.ahoo.wow.query.dataset.DatasetVisibility" to "a bean the application gives to filter visible datasets",
        "me.ahoo.wow.query.dataset.QueryDatasetAccess" to "aggregate access binding declared on a dataset's scope",
        "me.ahoo.wow.query.dataset.QueryDatasetScope" to "row scoping columns of a dataset",
        "me.ahoo.wow.query.dataset.QueryDataset" to "a read-only dataset served by the host",
        "me.ahoo.wow.query.dataset.QueryDatasetBuilder" to "Kotlin DSL builder for declaring a QueryDataset",
        "me.ahoo.wow.query.dataset.QueryDatasetFiles" to "loads JSON dataset declarations from classpath and config",
        "me.ahoo.wow.query.dataset.QueryDatasetLineage" to "how a dataset's sensitive column protection is resolved",
        "me.ahoo.wow.query.dataset.QueryDatasetSource" to "source table and protection lineage of a dataset",
        "me.ahoo.wow.query.dataset.QueryDatasetChange" to "lifecycle change emitted by QueryDatasets",
        "me.ahoo.wow.query.dataset.QueryDatasetListener" to "listener notified of QueryDatasets changes",
        "me.ahoo.wow.query.dataset.QueryDatasets" to "live registry bean of datasets served by the host",
        "me.ahoo.wow.query.descriptor.SemanticMetricDescriptor" to "predefined KPI metric declared on a dataset",
        "me.ahoo.wow.query.schema.DeclarationValue" to "known or unknown value wrapper in a dataset schema declaration",
        "me.ahoo.wow.query.schema.QuerySchemaDeclaration" to "schema declaration of a dataset's columns and semantics",
        "me.ahoo.wow.query.schema.QueryFieldDeclaration" to "field declaration inside a QuerySchemaDeclaration",
        "me.ahoo.wow.query.schema.QueryFieldDeclarationBuilder" to "Kotlin DSL builder for a QueryFieldDeclaration",
        "me.ahoo.wow.query.schema.QueryValueType" to "logical value type of a declared dataset field",
        "me.ahoo.wow.query.schema.QuerySemanticType" to "semantic meaning of a declared dataset field",
        "me.ahoo.wow.query.schema.Temporal" to "temporal semantic types of a declared dataset field",
        "me.ahoo.wow.spi.snapshot.RebuildSnapshot" to
            "the one system command an application could not name: the testing guide sends it, an authorizer names it",
        "me.ahoo.wow.spi.snapshot.SnapshotRebuilds" to
            "REBUILD_SNAPSHOT, the type an authorizer names; the rest is internal",
        // :kernel
        "me.ahoo.wow.kernel.DecideFunction" to "a decide handler held by AggregateModel",
        "me.ahoo.wow.kernel.EventUpgrade" to "an event revision upgrade function registered on AggregateModelBuilder",
        "me.ahoo.wow.kernel.AggregateModel" to "the compiled aggregate model returned by ModelProvider and aggregate DSL",
        "me.ahoo.wow.kernel.aggregate" to "Kotlin DSL entry point for building an AggregateModel",
        "me.ahoo.wow.kernel.AggregateModelBuilder" to "Kotlin DSL builder for declaring an AggregateModel",
        "me.ahoo.wow.kernel.CommandType" to "command metadata exposed on AggregateModel",
        "me.ahoo.wow.kernel.CommittedBinding" to "generated binding for a saga @OnCommitted handler",
        "me.ahoo.wow.kernel.Dependencies" to "dependency lookup given to generated ModelProvider bindings",
        "me.ahoo.wow.kernel.MissingDependencyException" to "thrown when a required handler dependency is missing",
        "me.ahoo.wow.kernel.AmbiguousDependencyException" to "thrown when multiple candidates match a handler dependency",
        "me.ahoo.wow.kernel.requestsOf" to "generated adapter normalizing derived command results",
        "me.ahoo.wow.kernel.InvalidDerivedRequestException" to "thrown when a saga derives an invalid command request",
        "me.ahoo.wow.kernel.EventType" to "event metadata exposed on AggregateModel",
        "me.ahoo.wow.kernel.HandlerRetry" to "retry policy attached to a processor or saga binding",
        "me.ahoo.wow.kernel.ModelProvider" to "SPI-free contract implemented by compiler-generated domain bindings",
        "me.ahoo.wow.kernel.ProcessorBinding" to "generated binding for a projection, reactor or saga processor",
        "me.ahoo.wow.kernel.StartFrom" to "starting position declared on a ProcessorBinding",
        "me.ahoo.wow.kernel.ExecutionSagaContext" to "SagaContext implementation for unit-testing sagas directly",
        "me.ahoo.wow.kernel.RejectionBinding" to "generated binding for a saga @OnRejected handler",
        "me.ahoo.wow.kernel.decisionOf" to "generated adapter normalizing decide function results",
        "me.ahoo.wow.kernel.eventsOf" to "generated adapter normalizing after-hook event results",
        "me.ahoo.wow.kernel.SagaMemberBinding" to "generated binding for one event handler of a saga",
        "me.ahoo.wow.kernel.UndeclaredSendException" to "thrown when a saga derives a command type not declared in sends",
        "me.ahoo.wow.kernel.eachEvent" to "generated adapter dispatching a commit's events to a handler",
        "me.ahoo.wow.kernel.Types" to "type-token helper emitted by compiler-generated bindings",
        "me.ahoo.wow.kernel.UndeclaredEventException" to "thrown when a decide function emits an undeclared event type",
        "me.ahoo.wow.kernel.UnreadableEventException" to "thrown when a stored event payload cannot be read",
        "me.ahoo.wow.kernel.memory.InMemoryTopics" to "in-memory topic transport used in tests and development hosts",
        "me.ahoo.wow.kernel.route.ServiceRouteHandler" to "generated binding for a service route handler",
        "me.ahoo.wow.kernel.route.RouteRequest" to "request passed to a ServiceRouteHandler",
        "me.ahoo.wow.kernel.route.MalformedRouteRequestException" to "thrown on a malformed service route parameter",
        "me.ahoo.wow.kernel.schedule.ScheduleJob" to "compiled schedule job model exposed by ModelProvider",
        "me.ahoo.wow.kernel.schedule.JobState" to "aggregate state of a declared schedule job",
        // :http
        "me.ahoo.wow.http.WowHttpOptions" to "HTTP route options configured by a host",
        "me.ahoo.wow.http.caller.CallerResolver" to "bean an application provides to authenticate HTTP callers",
        "me.ahoo.wow.http.caller.PublicCallers" to
            "bean resolving and checking public-port callers for custom controllers and filters",
        "me.ahoo.wow.http.internal.InternalPort" to
            "running internal server bean exposing boundPort and isRunning",
        "me.ahoo.wow.http.problem.Problem" to "RFC 9457 problem response model rendered by HTTP routes",
        // :client
        "me.ahoo.wow.client.UserCredential" to "callback supplying caller credentials on outbound client calls",
        "me.ahoo.wow.client.ForwardedHeaders" to "coroutine context element carrying forwarded request headers",
        "me.ahoo.wow.client.DatasetEntry" to "dataset entry returned by DatasetDirectory",
        "me.ahoo.wow.client.DatasetList" to "dataset listing returned by DatasetDirectory",
        "me.ahoo.wow.client.DatasetDirectory" to "client for discovering published datasets over HTTP",
        "me.ahoo.wow.client.queries" to "reified Kotlin extension opening DatasetQueries from DatasetDirectory",
        "me.ahoo.wow.client.Port" to "port selector (public or internal) used by EndpointResolver",
        "me.ahoo.wow.client.EndpointResolver" to "callback resolving service endpoints for WowClient",
        "me.ahoo.wow.client.NamedCommand" to "command identified by wire type name and JSON body",
        "me.ahoo.wow.client.PeerMode" to "peer routing mode configured on WowClientOptions",
        "me.ahoo.wow.client.RetryPolicy" to "retry policy configured on WowClientOptions",
        "me.ahoo.wow.client.WowClient" to "JVM HTTP client entry point for commands and queries",
        "me.ahoo.wow.client.WowClientOptions" to "options for building a WowClient",
        // :spring-boot
        "me.ahoo.wow.spring.boot.WowAutoConfiguration" to "core Spring Boot auto-configuration",
        "me.ahoo.wow.spring.boot.config.DevelopmentMode" to "bean reporting whether the host runs in development mode",
        "me.ahoo.wow.spring.boot.node.ServiceNodeListener" to "lifecycle listener bean notified on ServiceNode events",
        "me.ahoo.wow.spring.boot.observability.HealthAutoConfiguration" to "auto-configuration for Wow Actuator health",
        "me.ahoo.wow.spring.boot.observability.NodeSamplerAutoConfiguration" to "auto-configuration for node sampling",
        "me.ahoo.wow.spring.boot.observability.ObservabilityAutoConfiguration" to "auto-configuration for OTel metrics/spans",
        "me.ahoo.wow.spring.boot.openapi.SpringdocAutoConfiguration" to "auto-configuration for OpenAPI / springdoc",
        "me.ahoo.wow.spring.boot.openapi.WowOpenApiSecurity" to "bean declaring OpenAPI security schemes",
        "me.ahoo.wow.spring.boot.query.QueryAutoConfiguration" to "auto-configuration for Wow query routes and engine",
        "me.ahoo.wow.spring.boot.security.DecoratingCallerResolver" to "caller resolver wrapping another CallerResolver",
        "me.ahoo.wow.spring.boot.security.SignedInCallerResolver" to "DecoratingCallerResolver enforcing signed-in callers",
        "me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver" to "development-mode CallerResolver bean",
        "me.ahoo.wow.spring.boot.store.ClickHouseClientAutoConfiguration" to "auto-configuration for ClickHouse client",
        "me.ahoo.wow.spring.boot.store.DataSourceAutoConfiguration" to "auto-configuration for PostgreSQL DataSource",
        "me.ahoo.wow.spring.boot.store.MongoClientAutoConfiguration" to "auto-configuration for MongoDB client",
        "me.ahoo.wow.spring.boot.store.MongoPoolAutoConfiguration" to "auto-configuration for MongoDB pool settings",
        "me.ahoo.wow.spring.boot.store.HostBackends" to "bean holding the host's configured storage backends",
        "me.ahoo.wow.spring.boot.transport.SinkAutoConfiguration" to "auto-configuration for event sinks",
        "me.ahoo.wow.spring.boot.transport.TransportAutoConfiguration" to "auto-configuration for topic transports",
        // :runtime
        "me.ahoo.wow.runtime.admission.CallContext" to "context passed to CommandAuthorizer and CommandValidator",
        "me.ahoo.wow.runtime.admission.CallHeaders" to "headers read from a CallContext during command admission",
        "me.ahoo.wow.runtime.admission.CommandAction" to "what a CommandAuthorizer is asked to authorize",
        "me.ahoo.wow.runtime.admission.CommandAuthorizer" to "bean an application gives to authorize commands",
        "me.ahoo.wow.runtime.admission.CommandBody" to "command body representation held on ServerCommandRequest",
        "me.ahoo.wow.runtime.admission.CommandCandidate" to "command candidate inspected by a CommandValidator",
        "me.ahoo.wow.runtime.admission.CommandGateway" to "in-process command admission gateway bean",
        "me.ahoo.wow.runtime.admission.CommandInput" to "incoming command presented to a CommandTransformer",
        "me.ahoo.wow.runtime.admission.CommandTarget" to "aggregate target carried by a CommandInput",
        "me.ahoo.wow.runtime.admission.CommandTransformer" to
            "bean an application gives to transform or enrich incoming commands",
        "me.ahoo.wow.runtime.admission.CommandValidator" to "bean an application gives to validate commands",
        "me.ahoo.wow.runtime.admission.RouteAction" to "what a ServiceRouteAuthorizer is asked to authorize",
        "me.ahoo.wow.runtime.admission.ServerCommandRequest" to "admitted command request handled by CommandGateway",
        "me.ahoo.wow.runtime.admission.ServiceRouteAuthorizer" to
            "bean an application gives to authorize service routes",
        "me.ahoo.wow.runtime.admission.commandIs" to "reified Kotlin helper matching CommandAction command type",
        "me.ahoo.wow.runtime.contract.ContractDirectory" to
            "loaded local and peer Manifest contracts exposed on ServiceNode",
        "me.ahoo.wow.runtime.node.ServiceNode" to "running Wow service node bean",
        "me.ahoo.wow.runtime.sink.PublishedSinks" to "registry of published event sinks exposed by the host",
        "me.ahoo.wow.runtime.subscription.ParkedNotice" to "parked aggregate notice delivered to a ParkedNotifier",
        "me.ahoo.wow.runtime.subscription.ParkedNotifier" to
            "bean an application gives to observe parked subscription entries",
        // :reactor
        "me.ahoo.wow.reactor.awaitResult" to "generated adapter awaiting what a Reactor-style handler returned",
        // :openapi
        "me.ahoo.wow.openapi.ManifestOpenApi" to "builds the OpenAPI document of a service from its Manifest",
        "me.ahoo.wow.openapi.OpenApiOptions" to "what a ManifestOpenApi document says beyond the Manifest",
        "me.ahoo.wow.openapi.OpenApiSecurityScheme" to "security scheme a WowOpenApiSecurity bean declares",
        // :cosid
        "me.ahoo.wow.cosid.WowCosIdAutoConfiguration" to "auto-configuration for CosId aggregate id generators",
        // :cocache
        "me.ahoo.wow.cocache.StateViewCacheRegistrar" to
            "registers a StateViewCache bean for each state view the peer contracts name",
        "me.ahoo.wow.cocache.StateViewCaches" to
            "creates StateViewCache instances, also without Spring (guide/extensions/cocache.md)",
        "me.ahoo.wow.cocache.StateViewWriter" to "writes an owner's states into the cache StateViewCaches created",
        "me.ahoo.wow.cocache.WowCoCacheAutoConfiguration" to "auto-configuration for states shared through CoCache",
        // :compiler
        "me.ahoo.wow.compiler.model.ModelSymbolProcessorProvider" to
            "KSP's entry point of wow-compiler, which a domain build puts on its processor path",
    )

    /**
     * The published modules whose public top-level declarations each say what they are: a level, or an entry in
     * [APPLICATION_API]. Pure contract, model and test-kit modules (`:annotations`, `:api`, `:manifest`, `:query-api`,
     * `:models`, `:test-dsl`, `:test-query`, `:test-spring-boot`), modules whose main compilation carries no
     * `:annotations` (`:cocache-api`, `:tck-containers`, `:gradle-plugin`), and the no-dump tools (`:migrate-data`,
     * `:manifest-tools`) stay outside by design; `:clickhouse` and `:analytics-catalog-client` join once their
     * declarations are marked (#10498).
     */
    private val LEVELED = listOf(
        SPI, QUERY, KERNEL, RUNTIME, HTTP, CLIENT, SPRING_BOOT, COSEC, POSTGRES, MONGO, KAFKA, ELASTICSEARCH,
        OBSERVABILITY, SPRING_CLOUD, TCK, QUERY_TCK, REACTOR, OPENAPI, COSID, COCACHE, COMPILER,
    )

    private val TOP_LEVEL = Regex(
        """^(?:@\w+(?:\([^)]*\))?\s+)*(?:public )?(?:(?:data|sealed|abstract|open|final|enum|value|inline|fun|""" +
            """annotation|const|suspend|operator|infix|tailrec|lateinit|external) )*""" +
            """(class|interface|object|fun|val|var|typealias)\b\s*(?:<[^>]*>\s*)?(?:[\w.<>, ?*]+\.)?(`?\w+`?)""",
    )

    private val LEVELS = listOf("@WowSpi", "@InternalWowApi", "@ExperimentalWowApi")
    private val ANNOTATION_LINE = Regex("""^(?:@[A-Za-z_][\w.:]*(?:\([^)]*\))?\s*)+(?://.*)?$""")

    private fun leadingAnnotations(lines: List<String>, index: Int): List<String> =
        lines.subList(0, index).asReversed()
            .map(String::trim)
            .takeWhile { line ->
                line.startsWith("/**") ||
                    line.startsWith("*") ||
                    (!line.startsWith("@file:") && ANNOTATION_LINE.matches(line))
            }
            .filter { it.startsWith("@") }

    /**
     * The public top-level declarations of [LEVELED]'s sources that carry no level, outside [APPLICATION_API], as
     * `file:line: declaration`, and each allowed declaration no source still declares unmarked (a stale entry). A
     * declaration a backend uses is `@WowSpi`, one only Wow's own modules use `@InternalWowApi` (D483 ⑫): without one
     * it would freeze for 10.x while the ports or internals it serves may change in a minor.
     */
    fun unmarkedDeclarations(
        repositoryRoot: File,
        allowed: Map<String, String> = APPLICATION_API,
    ): List<String> {
        val unmarked = mutableListOf<Pair<String, String>>()
        LEVELED.forEach { module ->
            val root = File(repositoryRoot, "${module.dir}/src/main/kotlin")
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.forEach { file ->
                val lines = file.readLines()
                val pkg = lines.firstOrNull { it.startsWith("package ") }?.removePrefix("package ")?.trim().orEmpty()
                lines.forEachIndexed { index, line ->
                    val match = TOP_LEVEL.find(line) ?: return@forEachIndexed
                    val inline = LEVELS.any { it in line.substring(0, match.groups[1]!!.range.first) }
                    val annotations = leadingAnnotations(lines, index)
                    if (inline || annotations.any { annotation -> LEVELS.any(annotation::startsWith) }) {
                        return@forEachIndexed
                    }
                    val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
                    unmarked += "$pkg.${match.groupValues[2].trim('`')}" to "$path:${index + 1}: ${line.trim()}"
                }
            }
        }
        return unmarked.filter { (name, _) -> name !in allowed }.map { it.second } +
            (allowed.keys - unmarked.map { it.first }.toSet()).map { "stale entry: $it" }
    }

    private val SPI_REFERENCE = Regex("""me/ahoo/wow/spi/[\w/$]+""")

    /**
     * The public signatures of `:test-dsl`'s ABI dump that name a type from `:spi` (#8564): the test DSL is a frozen
     * user-facing surface and must not depend on `@WowSpi` types, which may change in a minor release and force domain
     * tests to opt in to `WowSpi`. As `dump: class: type`.
     */
    fun testDslSpiReferences(repositoryRoot: File): List<String> {
        val path = "${TEST_DSL.dir}/api/${TEST_DSL.name}.api"
        val dump = File(repositoryRoot, path).takeIf { it.isFile } ?: return emptyList()
        var owner = ""
        return dump.readLines().flatMap { line ->
            declaredClass(line)?.let { owner = it }
            if (ABI_SYNTHETIC.containsMatchIn(line)) return@flatMap emptyList()
            SPI_REFERENCE.findAll(line).map { "$path: $owner: ${it.value}" }.toList()
        }.distinct()
    }

    private val PUBLIC_LEVELS = listOf("@ExperimentalWowApi", "@WowSpi")

    /**
     * Declarations in [MODULES]'s production sources that carry `@InternalWowApi` alongside `@ExperimentalWowApi` or
     * `@WowSpi` on the same declaration (as `file:line: declaration`): an internal declaration is never a public
     * experimental or SPI surface. A public `@ExperimentalWowApi` or `@WowSpi` class whose *constructor* alone carries
     * `@InternalWowApi constructor(...)` is allowed.
     */
    fun doublyMarkedDeclarations(repositoryRoot: File): List<String> = MODULES.flatMap { module ->
        val root = File(repositoryRoot, "${module.dir}/src/main/kotlin")
        if (!root.isDirectory) return@flatMap emptyList()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.flatMap { file ->
            val path = file.relativeTo(repositoryRoot).invariantSeparatorsPath
            val lines = file.readLines()
            lines.mapIndexedNotNull { index, line ->
                val trimmed = line.trim()
                val match = TOP_LEVEL.find(trimmed) ?: return@mapIndexedNotNull null
                val prefix = trimmed.substring(0, match.groups[1]!!.range.first)
                val annotations = leadingAnnotations(lines, index)
                val hasInternal = "@InternalWowApi" in prefix || annotations.any { it.startsWith("@InternalWowApi") }
                val hasPublicLevel = PUBLIC_LEVELS.any { level ->
                    level in prefix || annotations.any { it.startsWith(level) }
                }
                if (hasInternal && hasPublicLevel) "$path:${index + 1}: $trimmed" else null
            }
        }.toList()
    }
}
