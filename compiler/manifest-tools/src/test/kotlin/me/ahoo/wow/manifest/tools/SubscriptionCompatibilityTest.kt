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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.schedule.JobScope
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.manifest.JobManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.BASELINE
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.COMMITTED
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.CONTEXT
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.context
import me.ahoo.wow.manifest.tools.CompatibilityFixtures.subscription
import me.ahoo.wow.manifest.tools.compat.removedSubscription
import org.junit.jupiter.api.Test

/** A subscription removed ([removedSubscription]): the handler added beside it that is likely its rename. */
class SubscriptionCompatibilityTest {
    private val baseline = BASELINE
    private val removed = baseline.contexts.single().subscriptions.single()

    /** The baseline with [removed] replaced by [added], a handler of another name. */
    private fun replacedBy(added: SubscriptionManifest): Manifest =
        baseline.copyWith(contexts = baseline.contexts.map { it.copyWith(subscriptions = listOf(added)) })

    private fun breaking(current: Manifest): List<String> =
        ManifestCompatibility.compare(baseline, current).breaking.map { it.toString() }

    private val renamed = removed.copyWith(
        name = "CartProjector.onItemPut",
        function = removed.function.copyWith(name = "onItemPut"),
    )

    @Test
    fun `a handler of the same processor reading the same source should be named its likely rename`() {
        breaking(replacedBy(renamed)).assert().containsExactly(
            "BREAKING contexts[shop].subscriptions[CartProjector.onItemAdded]: subscription removed: if " +
                "CartProjector.onItemPut is its handler renamed, annotate it @Name(\"onItemAdded\") to keep the " +
                "subscription, its checkpoint and its executions",
        )
    }

    @Test
    fun `a handler of another kind, processor, source context or aggregates should be no rename`() {
        listOf(
            renamed.copyWith(kind = SubscriptionKind.REACTOR),
            renamed.copyWith(function = renamed.function.copyWith(processor = "CartReporter")),
            renamed.copyWith(source = renamed.source.copyWith(context = "billing")),
            renamed.copyWith(source = renamed.source.copyWith(aggregates = listOf("order"))),
        ).forEach { added ->
            breaking(replacedBy(added)).assert().describedAs(added.toString()).containsExactly(
                "BREAKING contexts[shop].subscriptions[CartProjector.onItemAdded]: subscription removed",
            )
        }
    }

    @Test
    fun `a committed handler's receipts should be classified`() {
        val saga = "$CONTEXT.subscriptions[CheckoutSaga.onCommitted]"
        val baseline = BASELINE.context { it.copyWith(subscriptions = it.subscriptions + COMMITTED) }
        fun changes(committed: List<String>?) = ManifestCompatibility.compare(
            baseline,
            baseline.subscription { if (it.name == COMMITTED.name) it.copyWith(committed = committed) else it },
        ).changes.map { it.toString() }

        ManifestCompatibility.compare(baseline, BASELINE).changes.map { it.toString() }
            .assert().containsExactly("BREAKING $saga: subscription removed")
        changes(COMMITTED.committed).assert().isEmpty()
        changes(listOf("shop.cart.Checkout", "shop.cart.Pay")).assert().containsExactlyInAnyOrder(
            "BREAKING $saga.committed: command with handled commits shop.cart.Clear removed",
            "ADDITIVE $saga.committed: command with handled commits shop.cart.Pay added",
        )
        changes(
            emptyList()
        ).assert().containsExactly("ADDITIVE $saga.committed: handles the commits of any derived command")
        changes(null).assert().containsExactly("BREAKING $saga.committed: no longer handles commits")
        ManifestCompatibility.compare(
            baseline.subscription { if (it.name == COMMITTED.name) it.copyWith(committed = emptyList()) else it },
            baseline,
        ).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING $saga.committed: handles the commits of [shop.cart.Checkout, shop.cart.Clear] only, not of " +
                "any derived command",
        )
    }

    @Test
    fun `a schedule job's presence, name, and scope should be classified while rule defaults are not compared (#9035)`() {
        val sub = "$CONTEXT.subscriptions[CartProjector.onItemAdded]"
        val systemJob = JobManifest("expire-carts", "0 0 3 * * *", "UTC", JobScope.SYSTEM, Misfire.COALESCE)
        val withJob = baseline.subscription { it.copyWith(job = systemJob) }

        ManifestCompatibility.compare(baseline, withJob).changes.map { it.toString() }.assert()
            .containsExactly("ADDITIVE $sub.job: schedule job expire-carts added")
        ManifestCompatibility.compare(withJob, baseline).changes.map { it.toString() }.assert()
            .containsExactly("BREAKING $sub.job: schedule job expire-carts removed")

        val renamedJob = withJob.subscription { it.copyWith(job = systemJob.copyWith(name = "purge-carts")) }
        ManifestCompatibility.compare(withJob, renamedJob).changes.map { it.toString() }.assert().containsExactly(
            "BREAKING $sub.job.name: job name changed from expire-carts to purge-carts: existing job instances and " +
                "host configuration belong to the old name",
        )

        for ((from, to) in listOf(
            JobScope.SYSTEM to JobScope.TENANT,
            JobScope.TENANT to JobScope.SYSTEM,
            JobScope.SYSTEM to JobScope.SHARDED,
            JobScope.SHARDED to JobScope.TENANT,
        )) {
            val before = baseline.subscription { it.copyWith(job = systemJob.copyWith(scope = from)) }
            val after = baseline.subscription { it.copyWith(job = systemJob.copyWith(scope = to)) }
            ManifestCompatibility.compare(before, after).changes.map { it.toString() }.assert().containsExactly(
                "BREAKING $sub.job.scope: job scope changed from $from to $to: existing job instances belong to the " +
                    "old scope and nodes of the two releases run the job under different scopes during a rolling upgrade",
            )
        }

        // Operational schedule rule defaults (cron, timeZone, misfire) are not wire contract and produce no change.
        val retuned = withJob.subscription {
            it.copyWith(
                job = systemJob.copyWith(cron = "0 0 4 * * *", timeZone = "Asia/Shanghai", misfire = Misfire.CATCH_UP)
            )
        }
        ManifestCompatibility.compare(withJob, retuned).changes.assert().isEmpty()
    }
}
