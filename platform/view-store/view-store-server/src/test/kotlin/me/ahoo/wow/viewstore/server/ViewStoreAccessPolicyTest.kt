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

package me.ahoo.wow.viewstore.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessPolicy
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.CommandOutcome
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.WritePolicies
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.viewstore.api.ViewStoreContract
import me.ahoo.wow.viewstore.api.preferences.SetViewPreferences
import me.ahoo.wow.viewstore.api.wording.ClearDatasetWording
import me.ahoo.wow.viewstore.api.wording.SetDatasetWording
import me.ahoo.wow.viewstore.domain.ScopedIds
import me.ahoo.wow.viewstore.domain.ViewApps
import me.ahoo.wow.viewstore.domain.preferences.ViewPreferencesStateAccess
import me.ahoo.wow.viewstore.domain.view.BoardReferences
import me.ahoo.wow.viewstore.domain.view.SharedBoardReferences
import me.ahoo.wow.viewstore.domain.view.ViewStateAccess
import me.ahoo.wow.viewstore.domain.wording.DatasetWordingStateAccess
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * What a caller may not see is answered exactly like something that does not exist: the access policies of views,
 * preferences and dataset wordings keep a caller's writes to its own application as they keep its reads, so a write
 * from another application, or from none, is refused before the version is checked, while a derived command, which has
 * no caller, still reaches the aggregate.
 */
@OptIn(InternalWowApi::class, WowSpi::class)
class ViewStoreAccessPolicyTest {
    private val config = ViewStoreConfiguration()
    private val viewPolicy = config.viewAccess()
    private val preferencesPolicy = config.preferencesAccess()
    private val wordingPolicy = config.wordingAccess()

    /** An aggregate [policy] governs, of [owner], stored in [APP_A] under the attribute [appId]. */
    private class Stored(
        val name: String,
        val policy: AccessPolicy<*>,
        val ownership: Ownership,
        val appId: AccessAttribute<*, *>,
        val owner: String?,
    ) {
        fun allowedBy(predicate: AccessPredicate): Boolean = predicate.allows { attribute ->
            when (attribute) {
                AccessAttribute.OWNER -> owner
                appId -> APP_A
                else -> null
            }
        }
    }

    private val aggregates = listOf(
        Stored("view", viewPolicy, Ownership.OWNER, ViewStateAccess.APP_ID, "alice"),
        Stored("preferences", preferencesPolicy, Ownership.OWNER, ViewPreferencesStateAccess.APP_ID, "alice"),
        Stored("wording", wordingPolicy, Ownership.TENANT, DatasetWordingStateAccess.APP_ID, null),
    )

    private fun caller(app: String?): Caller = Caller.of(
        tenantId = TENANT,
        scope = Scope("alice"),
        subject = "alice",
        attributes = app?.let { mapOf(Caller.APP to listOf(it)) }.orEmpty(),
    )

    @Test
    fun `views, preferences and wordings should be read and written in the caller's own application alone`() {
        // The domain stores the application trimmed, so a caller's is compared trimmed too.
        val apps = mapOf(
            APP_A to true,
            "  $APP_A  " to true,
            APP_B to false,
            "  $APP_B  " to false,
            "  " to false,
            null to false,
        )
        for (stored in aggregates) {
            for ((app, allowed) in apps) {
                val caller = caller(app)
                stored.allowedBy(stored.policy.read(caller, stored.ownership)).assert()
                    .describedAs("${stored.name} read in [$app]").isEqualTo(allowed)
                stored.allowedBy(stored.policy.write(caller, stored.ownership)).assert()
                    .describedAs("${stored.name} written in [$app]").isEqualTo(allowed)
            }
        }
    }

    @Test
    fun `a clear from another application or from none should match a missing id, whatever version it expects`(): Unit =
        runBlocking {
            val (kernel, models) = kernelAndModels()
            val wordings = models.getValue(ViewStoreContract.DatasetWording.TYPE)
            val ref = wordings.type.ref(TENANT, ScopedIds.wording(TENANT, APP_A, DATASET, null))
            val missing = wordings.type.ref(TENANT, "missing-${UUID.randomUUID()}")
            kernel.execute(wordings, command(ref, SetDatasetWording(DATASET, title = "Sales"), caller(APP_A)))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)

            for (app in listOf(APP_B, null)) {
                for (expected in listOf(null, 1, 99, 0)) {
                    val clear = ClearDatasetWording(DATASET)
                    val refused = kernel.execute(wordings, command(ref, clear, caller(app), expected))
                    val absent = kernel.execute(wordings, command(missing, clear, caller(app), expected))
                    val refusal = (refused as CommandOutcome.Rejected).rejection
                    val absence = (absent as CommandOutcome.Rejected).rejection
                    val label = "in [$app] at $expected"
                    refusal.code.assert().describedAs(label).isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
                    refusal.code.assert().describedAs(label).isEqualTo(absence.code)
                    refusal.message.replace(ref.id, missing.id).assert().describedAs(label).isEqualTo(absence.message)
                }
            }

            // A derived command has no caller, and is kept to its application by the domain alone.
            kernel.execute(wordings, derived(ref, ClearDatasetWording(DATASET)))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        }

    @Test
    fun `a command that may create should be forbidden another application's preferences and wording`(): Unit =
        runBlocking {
            val (kernel, models) = kernelAndModels()
            val preferences = models.getValue(ViewStoreContract.ViewPreferences.TYPE)
            val wordings = models.getValue(ViewStoreContract.DatasetWording.TYPE)
            val preferencesRef = preferences.type.ref(
                TENANT,
                ScopedIds.preferences(TENANT, "alice", APP_A, "orders", null),
            )
            val wordingRef = wordings.type.ref(TENANT, ScopedIds.wording(TENANT, APP_A, DATASET, null))
            val order = SetViewPreferences("orders", order = listOf("v1"))
            val wording = SetDatasetWording(DATASET, title = "Orders")
            kernel.execute(preferences, command(preferencesRef, order, caller(APP_A)))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)
            kernel.execute(wordings, command(wordingRef, wording, caller(APP_A)))
                .assert().isInstanceOf(CommandOutcome.Committed::class.java)

            // Refused for whom it comes from, never for the version it expects.
            val refusedOrder = kernel.execute(preferences, command(preferencesRef, order, caller(APP_B), 99))
            (refusedOrder as CommandOutcome.Rejected).rejection.code.assert()
                .isEqualTo(FrameworkCodes.AGGREGATE_FORBIDDEN)
            val refusedWording = kernel.execute(wordings, command(wordingRef, wording, caller(APP_B), 99))
            (refusedWording as CommandOutcome.Rejected).rejection.code.assert()
                .isEqualTo(FrameworkCodes.AGGREGATE_FORBIDDEN)
        }

    @Test
    fun `a caller whose application is padded should create a wording and clear it`(): Unit = runBlocking {
        val (kernel, models) = kernelAndModels()
        val wordings = models.getValue(ViewStoreContract.DatasetWording.TYPE)
        val ref = wordings.type.ref(TENANT, ScopedIds.wording(TENANT, APP_A, DATASET, null))
        val padded = caller("  $APP_A  ")
        kernel.execute(wordings, command(ref, SetDatasetWording(DATASET, title = "Sales"), padded))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
        kernel.execute(wordings, command(ref, ClearDatasetWording(DATASET), padded, 1))
            .assert().isInstanceOf(CommandOutcome.Committed::class.java)
    }

    private fun kernelAndModels(): Pair<Kernel, Map<AggregateType, AggregateModel<*>>> {
        val dependencies = Dependencies.of(SharedBoardReferences { _, _, _, _ -> BoardReferences() })
        val models = ModelProvider.load().flatMap { it.models(dependencies) }
        val policies = WritePolicies.of(listOf(viewPolicy, preferencesPolicy, wordingPolicy), models)
        return Kernel(InMemoryEventLog(), policies = policies) to models.associateBy { it.type }
    }

    /** [body] as admission builds [caller]'s command: its application is the command's request fact. */
    private fun <C : Any> command(
        ref: AggregateRef,
        body: C,
        caller: Caller,
        expectedVersion: Int? = null,
    ): Command<C> {
        val id = UUID.randomUUID().toString()
        return Command(
            id = id,
            requestId = id,
            ref = ref,
            body = body,
            scope = caller.scope,
            headers = ViewApps.appOf(caller)?.let { mapOf(RequestFacts.APP_ID to it) }.orEmpty(),
            expectedVersion = expectedVersion,
            operator = caller.toOperator(),
            caller = caller,
        )
    }

    /** [body] as a saga derives it from a commit made in [APP_A]. */
    private fun <C : Any> derived(ref: AggregateRef, body: C): Command<C> {
        val id = UUID.randomUUID().toString()
        return Command(
            id = id,
            requestId = id,
            ref = ref,
            body = body,
            headers = mapOf(RequestFacts.APP_ID to APP_A),
            causation = Causation("corr-1", "cause-1"),
        )
    }

    private companion object {
        const val TENANT = "(0)"
        const val APP_A = "orders-console"
        const val APP_B = "other-console"
        const val DATASET = "shop.sales"
    }
}
