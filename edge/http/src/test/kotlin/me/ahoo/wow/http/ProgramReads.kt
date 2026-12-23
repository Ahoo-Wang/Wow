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

import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.Queries
import me.ahoo.wow.api.read.RowQueries
import me.ahoo.wow.client.EndpointResolver
import me.ahoo.wow.client.UserCredential
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.http.caller.DeclaredServices
import me.ahoo.wow.http.internal.InternalServer
import me.ahoo.wow.http.query.HttpQueries
import me.ahoo.wow.manifest.ManifestFragment
import me.ahoo.wow.query.admission.QueryBudget
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.policy.QueryEntryPolicy
import me.ahoo.wow.query.read.InProcessQueryApi
import me.ahoo.wow.query.read.ReadModels
import java.net.URI

/**
 * Every way a program reads the carts of [node]: in the node's own process, and with the Kotlin client, in service mode
 * over the internal port and in user mode over the public one.
 */
internal class ProgramReads(node: QueryNode, defaultListSize: Int = HttpQueries.DEFAULT_LIST_SIZE) : AutoCloseable {
    private val inProcess = InProcessQueryApi(
        QueryEngine.Builder(queryManifest()).snapshots(node.storage) { it == cartType }
            // The host's default (`wow.query.budgets.in-process.*`).
            .entryPolicy(QueryEntryPolicy(inProcess = QueryBudget.IN_PROCESS_DEFAULT))
            .build(),
        ReadModels.NONE,
        defaultListSize = defaultListSize,
    )
    private val public = InternalServer(node.http.routes)
    private val internal = InternalServer(
        peerReadRoutes(
            node.http.manifest,
            node.http.gateway,
            DeclaredServices.resolver(TENANT),
            node.http.httpQueries,
            node.http.reads,
        ),
    )
    private val endpoints = EndpointResolver.of(
        mapOf(CONTEXT to URI.create("http://${public.address}")),
        mapOf(CONTEXT to URI.create("http://${internal.address}")),
    )
    private val contracts = listOf(ManifestFragment(CONTEXT, node.http.manifest))
    private val service = WowClient.openService("orders", endpoints, contracts = contracts)
    private val user = WowClient.openUser(
        UserCredential { caller -> mapOf("X-User" to caller.subject!!) },
        endpoints,
        contracts = contracts,
    )

    /** Each way, by its name, to read the rows of [name], who owns them. */
    fun of(name: String): Map<String, RowQueries<*>> {
        val caller = Caller.of(tenantId = TENANT, scope = Scope(name), subject = name)
        val callers = mapOf<String, Queries>(
            "in process" to inProcess.of(caller),
            "the client in service mode" to service.queries.of(caller),
            "the client in user mode" to user.queries.of(caller),
        )
        return callers.flatMap { (entry, queries) ->
            val snapshots = queries.snapshots(cartType)
            listOf(entry to snapshots, "$entry, its rows dynamic" to snapshots.dynamic(Map::class.java))
        }.toMap()
    }

    override fun close() = listOf(service, user, internal, public).forEach(AutoCloseable::close)
}
