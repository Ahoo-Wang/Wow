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

package me.ahoo.wow.http

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import me.ahoo.wow.api.caller.TargetScope
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.http.caller.Authenticator
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.command.RequestHeaders
import me.ahoo.wow.http.matrix.MatrixCallers
import me.ahoo.wow.http.problem.ErrorStatuses
import me.ahoo.wow.http.problem.FailureProblems
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.http.query.QueryHandler
import me.ahoo.wow.query.admission.QueryTargets
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.DatasetQueryGateways
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.policy.AccessPolicies
import me.ahoo.wow.query.policy.AccessQueryPolicy
import me.ahoo.wow.query.policy.OwnerRestrictions
import me.ahoo.wow.query.policy.QueryOwnership
import me.ahoo.wow.query.policy.ReadAuthorizer
import me.ahoo.wow.query.policy.ScopeQueryPolicy
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.runtime.admission.CallContext
import me.ahoo.wow.runtime.admission.CallHeaders
import me.ahoo.wow.runtime.admission.CallRequest
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.tenant.TenantPolicy
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.server.coRouter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a caller may not see is answered exactly like something that does not exist: a dataset hidden by visibility, or
 * one a reserved target does not open, answers a describe (`GET`), a query (`POST`) and a streamed list (SSE) of
 * `/wow/dataset/{context}/{dataset}/query` as an unknown dataset does (status, error code, JSON body and response
 * headers), on the public and the internal peer-read port. A visible dataset with a forbidden target or a
 * read-authorizer denial still answers `403`.
 */
class DatasetInvisibilityParityTest {
    private val team = TargetScope.of(TENANT, Scope("(team)"))
    private val shared = TargetScope.of(scope = Scope("(shared)"))
    private val customerType = AggregateType("crm", "customer")
    private val claimsOnly: AccessPolicy<Cart> = accessPolicy { readWrite { allowAll() } }

    private val openName = DatasetName.of(CONTEXT, "open_sales")
    private val probeName = DatasetName.of(CONTEXT, "probe")

    private data class Harness(
        val http: HttpNode,
        val peer: WebTestClient,
        val datasets: QueryDatasets,
    )

    private fun baseDataset(
        name: DatasetName,
        bound: Boolean = false,
        tenantless: Boolean = false,
        ownerColumn: Boolean = true,
        source: QueryDatasetAccessSource? = null,
        extraField: String? = null,
        bindingName: String = name.name,
    ): QueryDataset = QueryDataset.of(name) {
        if (tenantless) tenantless() else tenant("tenant_id")
        if (ownerColumn) owner("owner_id")
        if (bound) access(cartType.toString(), "id")
        if (source != null) accessSource(source)
        identity("id")
        storage(InMemoryDatasetStorage.binding(bindingName))
        field("id") { types(QueryValueType.STRING) }
        if (!tenantless) field("tenant_id") { types(QueryValueType.STRING) }
        if (ownerColumn) field("owner_id") { types(QueryValueType.STRING) }
        if (extraField != null) field(extraField) { types(QueryValueType.STRING) }
    }

    private fun primarySource(rule: AccessRule?): QueryDatasetAccessSource = QueryDatasetAccessSource.of(
        alias = "p",
        aggregate = customerType,
        role = DatasetAccessSourceRole.PRIMARY,
        mode = DatasetJoinAccessMode.RESTRICT,
        accessColumnPrefix = "__access_p_",
        rawAccessColumn = "__access_p__raw",
        accessRule = rule,
        ownership = Ownership.OWNER,
    )

    private fun harness(
        list: List<QueryDataset>,
        ownership: Ownership = Ownership.OWNER,
        policies: List<AccessPolicy<*>> = listOf(claimsOnly),
        authorizer: ReadAuthorizer = ReadAuthorizer.ALLOW_ALL,
    ): Harness {
        val manifest = queryManifest(ownership = ownership)
        val storage = InMemoryDatasetStorage()
        storage.put(
            openName.name,
            listOf(
                WowJson.mapper.createObjectNode()
                    .put("id", "r-1")
                    .put("tenant_id", TENANT)
                    .put("owner_id", "(team)"),
            ),
        )
        val datasets = QueryDatasets(list)
        val tenants = TenantPolicy.CALLERS.withReserved(listOf(team, shared))
        val ownerships = QueryOwnership.of(manifest)
        val access = AccessPolicies.of(
            manifest,
            setOf(CONTEXT),
            policies,
            { state -> if (state == Cart::class.java) listOf(cartType) else emptyList() },
        )
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val queryPolicies = listOf(
            ScopeQueryPolicy(
                tenants = tenants,
                ownerships = ownerships,
                restrictions = access.ownerRestrictions(datasets::get),
                access = access,
            ),
        ) + if (access.governed.isEmpty()) emptyList() else listOf(AccessQueryPolicy(access))
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog,
            storage,
            policies = queryPolicies,
            authorizer = authorizer,
        )
        val http = HttpNode(
            manifest = manifest,
            callers = MatrixCallers.resolver,
            tenants = tenants,
            ownership = ownership,
        ) { HttpQueries(datasets = gateways, access = access, displayShared = true) }
        val peerRoutes = peerReadRoutes(
            manifest,
            http.gateway,
            DeclaredServices.resolver(TENANT),
            http.httpQueries,
            http.reads,
        )
        return Harness(http, WebTestClient.bindToRouterFunction(peerRoutes).build(), datasets)
    }

    private fun ginaTeamHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> =
        mapOf(
            MatrixCallers.HEADER to "gina",
            WowHeaders.SCOPE to """tenant="$TENANT", owner="(team)"""",
        ) + extra

    private fun ginaStreamHeaders(): Map<String, String> =
        ginaTeamHeaders(mapOf(HttpHeaders.ACCEPT to MediaType.TEXT_EVENT_STREAM_VALUE))

    private fun peerCallHeader(
        tenant: String = "globex",
        subject: String = "gina",
        target: TargetScope? = team,
        crossScope: Boolean = false,
    ): String = CallHeaders.format(
        CallContext(
            commandId = "c-1",
            tenantId = tenant,
            scope = Scope(subject),
            causation = null,
            operator = Operator(subject, tenant),
            request = CallRequest(crossScope, target),
        ),
    )

    private fun peerPost(
        client: WebTestClient,
        path: String,
        body: String = COUNT_QUERY,
        call: String = peerCallHeader(),
        accept: MediaType = MediaType.ALL,
    ): Answer = client.post().uri(path)
        .accept(accept)
        .header(WowHeaders.SERVICE, SERVICE)
        .header(WowHeaders.CALL, call)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(body)
        .answer()

    private fun peerGet(
        client: WebTestClient,
        path: String,
        call: String = peerCallHeader(),
        accept: MediaType = MediaType.ALL,
    ): Answer = client.get().uri(path)
        .accept(accept)
        .header(WowHeaders.SERVICE, SERVICE)
        .header(WowHeaders.CALL, call)
        .answer()

    private fun pathOf(name: DatasetName): String = "/wow/dataset/$CONTEXT/${name.name}/query"

    /** A describe and a query of [name], each on the public and the peer port of [harness], by the entry it takes. */
    private fun reads(harness: Harness, name: DatasetName): Map<String, () -> Answer> {
        val path = pathOf(name)
        return mapOf(
            "public GET" to { harness.http.get(path, null, ginaTeamHeaders()) },
            "public POST" to { harness.http.post(path, COUNT_QUERY, null, ginaTeamHeaders()) },
            "peer GET" to { peerGet(harness.peer, path) },
            "peer POST" to { peerPost(harness.peer, path) },
        )
    }

    /** [reads], and a streamed list, whose events are no JSON for an [Answer] unless it is refused. */
    private fun requests(harness: Harness, name: DatasetName): Map<String, () -> Answer> {
        val path = pathOf(name)
        return reads(harness, name) + mapOf(
            "public SSE" to { harness.http.post(path, LIST_QUERY, null, ginaStreamHeaders()) },
            "peer SSE" to { peerPost(harness.peer, path, LIST_QUERY, accept = MediaType.TEXT_EVENT_STREAM) },
        )
    }

    /** What [harness] answers a describe, a query and a streamed list of [name], on its public and its peer port. */
    private fun answers(harness: Harness, name: DatasetName): Map<String, Answer> =
        requests(harness, name).mapValues { (_, request) -> request() }

    /** Asserts [name] is described and queried on both ports of [harness]: the positive control of a 404. */
    private fun assertServed(label: String, harness: Harness, name: DatasetName = openName) {
        for ((entry, request) in reads(harness, name)) {
            request().status.assert().describedAs("$label $entry").isEqualTo(200)
        }
    }

    /**
     * Asserts [actual], the answer for [actualName], is the 404 [absent] is for [absentName]: the requested name is all
     * that differs, in the body as it was sent too. The names are as long as each other, so that `Content-Length` is
     * compared as it is.
     */
    private fun assertExact404Parity(
        label: String,
        actual: Answer,
        absent: Answer,
        actualName: DatasetName = probeName,
        absentName: DatasetName = actualName,
    ) {
        actual.status.assert().describedAs("$label expected 404").isEqualTo(404)
        actual.status.assert().describedAs("$label status parity").isEqualTo(absent.status)
        actual.body!!["code"].asString().assert().describedAs("$label code")
            .isEqualTo(FrameworkCodes.QUERY_DATASET_NOT_FOUND)
        actual.contentType.assert().describedAs("$label content-type").isEqualTo(absent.contentType)
        json.readTree(actual.body.toString().replace(actualName.name, absentName.name)).assert()
            .describedAs("$label body parity").isEqualTo(absent.body)
        actual.text!!.replace(actualName.name, absentName.name).assert()
            .describedAs("$label serialized body parity").isEqualTo(absent.text)
        actual.headers.contentLength.assert().describedAs("$label content-length parity")
            .isEqualTo(absent.headers.contentLength)
        actual.headers.headerSet().associate { (k, v) -> k.lowercase() to v }.assert()
            .describedAs("$label headers parity")
            .isEqualTo(absent.headers.headerSet().associate { (k, v) -> k.lowercase() to v })
    }

    @Test
    fun `absent, invisible and unopened datasets of one node differ in their name alone on GET, POST and SSE`() {
        val invisibleName = DatasetName.of(CONTEXT, "cloak")
        val absentName = DatasetName.of(CONTEXT, "ghost")
        val node = harness(
            listOf(
                baseDataset(openName),
                baseDataset(probeName, bound = true),
                baseDataset(invisibleName, ownerColumn = false),
            ),
        )
        val absent = answers(node, absentName)
        for (name in listOf(invisibleName, probeName)) {
            for ((entry, answer) in answers(node, name)) {
                assertExact404Parity("${name.name} $entry", answer, absent.getValue(entry), name, absentName)
            }
        }
        // Positive control: the opened dataset streams to the same caller. Its events are no JSON for an Answer.
        node.http.client.post().uri(pathOf(openName))
            .headers { http -> ginaStreamHeaders().forEach { (name, value) -> http.set(name, value) } }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(LIST_QUERY)
            .exchange()
            .expectStatus().isOk
    }

    @Test
    fun `unopened and hidden datasets match unknown dataset byte-for-byte on public and peer query and describe`() {
        val shapes = listOf(
            "bound to governed policy without owner" to (
                baseDataset(probeName, bound = true) to (Ownership.OWNER to listOf(claimsOnly))
                ),
            "primary source rule without owner" to (
                baseDataset(probeName, source = primarySource(AccessRule.Allow)) to (Ownership.OWNER to emptyList())
                ),
            "primary source decided elsewhere" to (
                baseDataset(probeName, source = primarySource(null)) to (Ownership.OWNER to emptyList())
                ),
            "bound to tenant-owned aggregate" to (
                baseDataset(probeName, bound = true) to (Ownership.TENANT to emptyList())
                ),
            "tenantless and unopened by reserved target" to (
                baseDataset(probeName, bound = true, tenantless = true) to (Ownership.OWNER to listOf(claimsOnly))
                ),
        )
        for ((label, spec) in shapes) {
            val (probe, config) = spec
            val (ownership, policies) = config
            val present = harness(listOf(baseDataset(openName), probe), ownership, policies)
            val absent = answers(harness(listOf(baseDataset(openName)), ownership, policies), probeName)

            for ((entry, answer) in answers(present, probeName)) {
                assertExact404Parity("$label $entry", answer, absent.getValue(entry))
            }
            assertServed("$label control", present)
        }
    }

    @Test
    fun `unopened and invisible datasets match unknown dataset on SSE, invalid JSON, bad Accept, and listings`() {
        val hiddenName = DatasetName.of(CONTEXT, "hidden_no_owner")
        val present = harness(
            listOf(
                baseDataset(openName),
                baseDataset(probeName, bound = true),
                baseDataset(hiddenName, ownerColumn = false),
            ),
        )
        val absent = harness(listOf(baseDataset(openName)))

        val textHeaders = ginaTeamHeaders(mapOf(HttpHeaders.ACCEPT to MediaType.TEXT_PLAIN_VALUE))
        val requests: Map<String, Harness.(String) -> Answer> = mapOf(
            "SSE list" to { http.post(it, LIST_QUERY, null, ginaStreamHeaders()) },
            "invalid JSON public POST" to { http.post(it, NO_JSON, null, ginaTeamHeaders()) },
            "invalid JSON peer POST" to { peerPost(peer, it, NO_JSON) },
            "unacceptable Accept public GET" to { http.get(it, null, textHeaders) },
            "unacceptable Accept peer GET" to { peerGet(peer, it, accept = MediaType.TEXT_PLAIN) },
        )
        for ((label, request) in requests) {
            for (name in listOf(probeName, hiddenName)) {
                val path = pathOf(name)
                assertExact404Parity("$label of ${name.name}", present.request(path), absent.request(path), name)
            }
        }
        // Positive control: the same requests of the opened dataset are answered for what is wrong with them.
        for ((label, status) in listOf("invalid JSON" to 400, "unacceptable Accept" to 406)) {
            for ((entry, request) in requests.filterKeys { it.startsWith(label) }) {
                present.request(pathOf(openName)).status.assert().describedAs("$entry control").isEqualTo(status)
            }
        }
        // Both listings omit the unopened and invisible datasets while keeping the opened one.
        present.http.get("/wow/dataset", null, ginaTeamHeaders()).body!!["datasets"].values()
            .map { it["name"].asString() }.assert().containsExactly(openName.toString())
        present.peer.get().uri("/wow/dataset")
            .header(WowHeaders.SERVICE, SERVICE)
            .header(WowHeaders.CALL, peerCallHeader())
            .answer().body!!["datasets"].values()
            .map { it["name"].asString() }.assert().containsExactly(openName.toString())
    }

    /** A node that serves [initial] until its first read is authorized, which makes [change] first. */
    private inner class Changing(
        private val decision: Authorization = Authorization.Allowed,
        private val initial: QueryDataset = baseDataset(probeName),
        private val change: QueryDatasets.() -> Unit,
    ) {
        private val changed = AtomicBoolean(false)
        private val node: Harness = harness(
            listOf(initial),
            authorizer = ReadAuthorizer { _, _ ->
                if (changed.compareAndSet(false, true)) served().change()
                decision
            },
        )

        private fun served(): QueryDatasets = node.datasets

        /** The answer of [entry], which the change was made under. */
        fun answer(label: String, entry: String): Answer =
            requests(node, probeName).getValue(entry)().also {
                changed.get().assert().describedAs("$label changed under $entry").isTrue()
            }
    }

    @Test
    fun `dataset that leaves or turns unopened or invisible while a read is authorized still answers 404`() {
        val changes: Map<String, QueryDatasets.() -> Unit> = mapOf(
            "replaced with an unopened definition" to { replace(baseDataset(probeName, bound = true)) },
            "replaced with an invisible definition" to { replace(baseDataset(probeName, ownerColumn = false)) },
            "removed" to { remove(probeName) },
        )
        val absent = answers(harness(listOf(baseDataset(openName))), probeName)
        for ((label, change) in changes) {
            for ((entry, expected) in absent) {
                assertExact404Parity("$label under $entry", Changing(change = change).answer(label, entry), expected)
            }
        }
    }

    @Test
    fun `dataset replaced while a read is authorized is served when still opened, and a denied read stays 403`() {
        val changes: Map<String, QueryDatasets.() -> Unit> = mapOf(
            "opened" to { replace(baseDataset(probeName)) },
            "unopened" to { replace(baseDataset(probeName, bound = true)) },
        )
        for (entry in listOf("public GET", "public POST", "peer GET", "peer POST")) {
            Changing(change = changes.getValue("opened")).answer("opened", entry).status.assert()
                .describedAs("opened under $entry").isEqualTo(200)
            for ((label, change) in changes) {
                Changing(Authorization.Denied.of("denied"), change = change).answer(label, entry)
                    .assertQueryProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
            }
        }
    }

    @Test
    fun `unavailable dataset replaced by a hidden one answers 404, while a still-visible one stays 409`() {
        val unavailable = baseDataset(probeName).withUnavailable("needs revision")
        val absent = answers(harness(listOf(baseDataset(openName))), probeName)
        val hiddenChanges: Map<String, QueryDatasets.() -> Unit> = mapOf(
            "replaced with an unopened definition" to { replace(baseDataset(probeName, bound = true)) },
            "replaced with an invisible definition" to { replace(baseDataset(probeName, ownerColumn = false)) },
            "removed" to { remove(probeName) },
        )
        for ((label, change) in hiddenChanges) {
            for ((entry, expected) in absent) {
                val actual = Changing(initial = unavailable, change = change).answer(label, entry)
                assertExact404Parity("unavailable $label under $entry", actual, expected)
            }
        }
        // Still visible (replaced with another visible definition, or unchanged): 409 dataset-unavailable stays.
        for (entry in absent.keys) {
            Changing(initial = unavailable, change = { replace(unavailable) }).answer("still visible", entry)
                .assertQueryProblem(409, FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
            Changing(initial = unavailable, change = {}).answer("unchanged", entry)
                .assertQueryProblem(409, FrameworkCodes.QUERY_DATASET_UNAVAILABLE)
        }
    }

    @Test
    fun `hidden dataset matches unknown while a visible one with a forbidden target or denied read stays 403`() {
        val hiddenNoOwner = baseDataset(probeName, ownerColumn = false)
        val present = harness(listOf(baseDataset(openName), hiddenNoOwner), policies = emptyList())
        val absent = harness(listOf(baseDataset(openName)), policies = emptyList())
        val probePath = pathOf(probeName)
        val openPath = pathOf(openName)

        // Hidden matches unknown under the caller's own scope, and a reserved target of its own and of another tenant.
        for (headers in listOf(
            mapOf(MatrixCallers.HEADER to "alice"),
            mapOf(MatrixCallers.HEADER to "alice", WowHeaders.SCOPE to """owner="(shared)""""),
            ginaTeamHeaders(),
        )) {
            assertExact404Parity(
                "visibility-hidden POST $headers",
                present.http.post(probePath, COUNT_QUERY, null, headers),
                absent.http.post(probePath, COUNT_QUERY, null, headers),
            )
            assertExact404Parity(
                "visibility-hidden GET $headers",
                present.http.get(probePath, null, headers),
                absent.http.get(probePath, null, headers),
            )
        }

        // Visible dataset with forbidden targets still gets 403.
        val forbiddenHeaders = listOf(
            mapOf(MatrixCallers.HEADER to "alice", WowHeaders.SCOPE to """owner="bob""""),
            mapOf(MatrixCallers.HEADER to "gina", WowHeaders.SCOPE to """tenant="$TENANT", owner="bob""""),
            mapOf(MatrixCallers.HEADER to "admin", WowHeaders.SCOPE to "tenant=*"),
        )
        for (headers in forbiddenHeaders) {
            present.http.post(openPath, COUNT_QUERY, null, headers)
                .assertQueryProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
            present.http.get(openPath, null, headers)
                .assertQueryProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
        }

        // ReadAuthorizer denial on visible dataset stays 403; auth 401 and malformed Wow-Scope 400 keep precedence.
        val denied = harness(
            listOf(baseDataset(openName)),
            policies = emptyList(),
            authorizer = ReadAuthorizer { _, _ -> Authorization.Denied.of("denied") },
        )
        denied.http.post(openPath, COUNT_QUERY, null, mapOf(MatrixCallers.HEADER to "alice"))
            .assertQueryProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
        denied.http.get(openPath, null, mapOf(MatrixCallers.HEADER to "alice"))
            .assertQueryProblem(403, FrameworkCodes.AUTH_FORBIDDEN)
        present.http.get(openPath, null).status.assert().isEqualTo(401)
        present.http.get(
            openPath,
            null,
            mapOf(MatrixCallers.HEADER to "alice", WowHeaders.SCOPE to "tenant=()"),
        ).assertQueryProblem(400, FrameworkCodes.REQUEST_MALFORMED)
    }

    private fun datasetStorage(rowsByBinding: Map<String, String>): InMemoryDatasetStorage =
        InMemoryDatasetStorage().apply {
            for ((binding, rowId) in rowsByBinding) {
                put(
                    binding,
                    listOf(
                        WowJson.mapper.createObjectNode()
                            .put("id", rowId).put("tenant_id", TENANT).put("owner_id", "(team)"),
                    ),
                )
            }
        }

    /**
     * A [QueryHandler] wired with a hook inside [OwnerRestrictions.restricts], which fires after `dataset()` reads
     * `queries.datasets[name]` and before `queryCaller` finishes (and again inside `recheck()`).
     */
    private fun racingClient(
        initial: QueryDataset,
        rowsByBinding: Map<String, String> = emptyMap(),
        authorizer: (QueryDatasets) -> ReadAuthorizer = { ReadAuthorizer.ALLOW_ALL },
        onTargetCheck: (Int, QueryDatasets) -> Unit,
    ): WebTestClient {
        val manifest = queryManifest(ownership = Ownership.OWNER)
        val storage = datasetStorage(rowsByBinding)
        val datasets = QueryDatasets(listOf(initial))
        val tenants = TenantPolicy.CALLERS.withReserved(listOf(team, shared))
        val ownerships = QueryOwnership.of(manifest)
        val access = AccessPolicies.of(
            manifest,
            setOf(CONTEXT),
            listOf(claimsOnly),
            { state -> if (state == Cart::class.java) listOf(cartType) else emptyList() },
        )
        val catalog = QuerySchemaCatalog(
            storages = QueryBackendStorages(datasetBindings = storage, datasets = datasets),
            compiler = QueryModelCompiler.of(datasets = datasets),
            datasets = datasets,
        )
        val baseRestrictions = access.ownerRestrictions { datasets[it] }
        val calls = AtomicInteger(0)
        val racingRestrictions = object : OwnerRestrictions {
            override fun refusalOf(ref: QueryModelRef, target: TargetScope): String? =
                baseRestrictions.refusalOf(ref, target)

            override fun restricts(ref: QueryModelRef, ownership: Ownership, acting: Caller, ownerId: String): Boolean {
                onTargetCheck(calls.incrementAndGet(), datasets)
                return baseRestrictions.restricts(ref, ownership, acting, ownerId)
            }
        }
        val policies = listOf(
            ScopeQueryPolicy(
                tenants = tenants,
                ownerships = ownerships,
                restrictions = access.ownerRestrictions(datasets::get),
                access = access,
            ),
            AccessQueryPolicy(access),
        )
        val gateways = DatasetQueryGateways.of(
            datasets,
            catalog,
            storage,
            policies = policies,
            authorizer = authorizer(datasets),
        )
        val statuses = ErrorStatuses(manifest)
        val problems = FailureProblems.of(manifest, statuses, emptyList())
        val handler = QueryHandler(
            HttpQueries(datasets = gateways, access = access, displayShared = true),
            Authenticator.public(MatrixCallers.resolver, statuses, WowHttpOptions(), problems),
            RequestHeaders(statuses, publicPort = true),
            statuses,
            QueryTargets(tenants, ownerships, racingRestrictions, crossTenant = false),
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
            problems,
        )
        val router = coRouter {
            GET(pathOf(probeName)) { handler.describeDataset(it, probeName) }
            POST(pathOf(probeName)) { handler.queryDataset(it, probeName) }
        }
        return WebTestClient.bindToRouterFunction(router).build()
    }

    private fun racingGet(client: WebTestClient): Answer = client.get().uri(pathOf(probeName))
        .headers { h -> ginaTeamHeaders().forEach(h::set) }
        .answer()

    private fun racingPost(client: WebTestClient, body: String = LIST_QUERY): Answer =
        client.post().uri(pathOf(probeName))
            .headers { h -> ginaTeamHeaders().forEach(h::set) }
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(body)
            .answer()

    @Test
    fun `dataset swapped between gateway lookup and target check uses one consistent definition`() {
        val absentClient = racingClient(baseDataset(openName)) { _, _ -> }
        val absentGet = racingGet(absentClient)
        val absentPost = racingPost(absentClient)
        val oldUnopened = baseDataset(probeName, bound = true, extraField = "old_col", bindingName = "probe_old")
        val newOpened = baseDataset(probeName, bound = false, extraField = "new_col", bindingName = "probe_new")
        val rows = mapOf("probe_old" to "old-secret", "probe_new" to "new-open")

        // Unopened -> opened during admission: must NOT execute the old unopened gateway; uses the new opened one.
        val getOpened = racingGet(
            racingClient(oldUnopened, rows) { call, ds -> if (call == 1) ds.replace(newOpened) },
        )
        getOpened.status.assert().isEqualTo(200)
        val describedFields = getOpened.body!!["fields"].values().map { it["path"].asString() }
        describedFields.assert().contains("new_col")
        describedFields.assert().doesNotContain("old_col")

        val postOpened = racingPost(
            racingClient(oldUnopened, rows) { call, ds -> if (call == 1) ds.replace(newOpened) },
        )
        postOpened.status.assert().isEqualTo(200)
        postOpened.body!!["list"].values().map { it["id"].asString() }.assert().containsExactly("new-open")

        // Opened -> invisible during admission: both GET and POST must answer 404 identically to absent.
        val invisible = baseDataset(probeName, ownerColumn = false)
        assertExact404Parity(
            "admission swap opened -> invisible GET",
            racingGet(racingClient(newOpened, rows) { call, ds -> if (call == 1) ds.replace(invisible) }),
            absentGet,
        )
        assertExact404Parity(
            "admission swap opened -> invisible POST",
            racingPost(racingClient(newOpened, rows) { call, ds -> if (call == 1) ds.replace(invisible) }),
            absentPost,
        )

        // Opened -> removed during admission: both GET and POST must answer 404 identically to absent.
        assertExact404Parity(
            "admission swap opened -> removed GET",
            racingGet(racingClient(newOpened, rows) { call, ds -> if (call == 1) ds.remove(probeName) }),
            absentGet,
        )
        assertExact404Parity(
            "admission swap opened -> removed POST",
            racingPost(racingClient(newOpened, rows) { call, ds -> if (call == 1) ds.remove(probeName) }),
            absentPost,
        )
    }

    @Test
    fun `recheck double swap and sustained thrashing fail closed with 404 parity`() {
        val absentGet = racingGet(racingClient(baseDataset(openName)) { _, _ -> })
        val oldUnopened = baseDataset(probeName, bound = true)
        val newOpened = baseDataset(probeName, bound = false)
        val invisible = baseDataset(probeName, ownerColumn = false)

        // Double swap during describe recheck: opened -> visible unopened (in authorizer) -> invisible opened
        // (during targets.recheck); recheck loops and rejects the invisible definition with 404 parity.
        val swappedInAuth = AtomicBoolean(false)
        val recheckClient = racingClient(
            initial = newOpened,
            authorizer = { ds ->
                ReadAuthorizer { _, _ ->
                    if (swappedInAuth.compareAndSet(false, true)) ds.replace(oldUnopened)
                    Authorization.Allowed
                }
            },
        ) { call, ds -> if (call == 2) ds.replace(invisible) }
        assertExact404Parity("recheck double swap GET", racingGet(recheckClient), absentGet)

        // Sustained thrashing across all bounded consistency retries fails closed with 404 parity.
        assertExact404Parity(
            "admission thrashing exhausts retries GET",
            racingGet(racingClient(newOpened) { _, ds -> ds.replace(newOpened) }),
            absentGet,
        )
        val recheckThrash = AtomicBoolean(false)
        assertExact404Parity(
            "recheck thrashing exhausts retries GET",
            racingGet(
                racingClient(
                    initial = newOpened,
                    authorizer = { ds ->
                        ReadAuthorizer { _, _ ->
                            if (recheckThrash.compareAndSet(false, true)) ds.replace(newOpened)
                            Authorization.Allowed
                        }
                    },
                ) { call, ds -> if (call >= 2) ds.replace(newOpened) },
            ),
            absentGet,
        )
    }

    private companion object {
        const val SERVICE = "bff-service"
        const val COUNT_QUERY = """{"kind":"count","filter":{"op":"match-all"}}"""
        const val LIST_QUERY = """{"kind":"list","filter":{"op":"match-all"},"limit":10}"""
        const val NO_JSON = "{not-json"
    }
}
