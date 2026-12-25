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

package me.ahoo.wow.example.eshop.e2e.cluster

import kotlinx.coroutines.flow.toList
import me.ahoo.wow.api.query.dsl.listQuery
import me.ahoo.wow.api.read.snapshots
import me.ahoo.wow.example.eshop.e2e.json
import me.ahoo.wow.ops.api.parked.OpsContract
import me.ahoo.wow.ops.api.parked.ParkedStateView
import me.ahoo.wow.ops.api.topology.TopologyStateView
import me.ahoo.wow.ops.api.topology.TopologyStatus
import java.time.Instant

/**
 * The ops loop's tools (G.3 ④): the simulated payment gateway's outage in every payment pod, and the ops service's
 * parked entries as an operator reads them through the gateway.
 */
class OpsDesk(private val kube: Kube, private val report: ClusterReport, private val shop: Shop) {
    /**
     * Creates ([down]) or removes the simulated payment gateway's outage file in every payment pod; the outage is a
     * fault of the report, so the errors it causes are allowed.
     */
    fun outage(down: Boolean) {
        if (down) {
            synchronized(report) { report.faults += Fault("payment gateway outage", Instant.now()) }
        } else {
            synchronized(report) { report.faults.last { it.name == "payment gateway outage" }.end = Instant.now() }
        }
        val command = if (down) arrayOf("touch", OUTAGE_FILE) else arrayOf("rm", "-f", OUTAGE_FILE)
        kube.pods("eshop-payment-service").filter { !it.deleting }.forEach { pod ->
            kube.exec(
                pod.name,
                *command,
            ).let { check(it.ok) { "${command.joinToString(" ")} in ${pod.name}: ${it.err}" } }
        }
    }

    /** The ids of the entries ops lists as exhausted that failed since [since], as an operator queries them. */
    fun exhausted(since: Long): List<String> = shop.query(Who.OPERATOR) {
        snapshots<ParkedStateView>().list(
            listQuery {
                filter {
                    OpsContract.Parked.STATE__CONTEXT eq "eshop-payment"
                    OpsContract.Parked.STATE__STATUS eq "exhausted"
                    OpsContract.Parked.STATE__FAILED_AT gte since
                }
            },
        ).toList().map { it.ref.id }
    }

    fun entry(id: String): ParkedStateView? = shop.query(Who.OPERATOR) {
        snapshots<ParkedStateView>().state(id)?.state
    }

    /** Context names currently active in `ops.topology`, as an operator queries them through the gateway. */
    fun activeTopologies(): Set<String> = shop.query(Who.OPERATOR) {
        snapshots<TopologyStateView>().list(
            listQuery {
                filter {
                    OpsContract.Topology.STATE__STATUS eq TopologyStatus.ACTIVE
                }
            },
        ).toList().map { it.ref.id }.toSet()
    }

    /** Per-context freshness (`lastReadAt` to `failure`) reported by `GET /ops/topology-reads` through the gateway. */
    fun topologyReads(): Map<String, Pair<Long?, String?>> {
        val answer = shop.get("/ops/topology-reads", Who.OPERATOR)
        check(answer.status == ShopFlows.OK) { "GET /ops/topology-reads answered ${answer.status}: ${answer.body}" }
        return json.readTree(answer.body)["contexts"].values().associate { row ->
            val context = row["context"].asString()
            val lastReadAt = row["lastReadAt"]?.takeIf { !it.isNull }?.asLong()
            val failure = row["failure"]?.takeIf { !it.isNull }?.asString()
            context to (lastReadAt to failure)
        }
    }

    private companion object {
        const val OUTAGE_FILE = "/tmp/gateway.down"
    }
}
