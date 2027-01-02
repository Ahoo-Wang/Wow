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

package me.ahoo.wow.analytics.catalog.server

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContext
import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.analytics.catalog.api.dataset.ConfigureDatasetDistribution
import me.ahoo.wow.analytics.catalog.api.dataset.PromoteDatasetChannel
import me.ahoo.wow.analytics.catalog.api.source.ApproveSensitivityChange
import me.ahoo.wow.analytics.catalog.api.source.DraftSource
import me.ahoo.wow.analytics.catalog.api.source.MarkSourceReviewed
import me.ahoo.wow.analytics.catalog.api.source.SyncSource
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.policy.ReadAction
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test

class AnalyticsCatalogAuthorizerTest {
    private val source = AnalyticsCatalogContract.Source.TYPE.ref("t", "s-1")

    private fun action(type: Class<*>): CommandAction = CommandAction.of(
        CommandType.of(
            "${AnalyticsCatalogContext.NAME}.${AnalyticsCatalogContract.Source.NAME}.${type.simpleName}",
            type
        ),
        source,
        Scope.NONE,
        Creation.NONE,
    )

    private fun caller(vararg roles: String): Caller = Caller.of(
        subject = "u",
        roles = roles.toList(),
    )

    @Test
    fun `an administrator should send the catalog's commands, an approver only the approval`(): Unit = runBlocking {
        val authorizer = AnalyticsCatalogAuthorizer()
        authorizer.authorize(caller(AnalyticsCatalogRoles.ADMIN), action(DraftSource::class.java))
            .assert().isEqualTo(Authorization.Allowed)
        authorizer.authorize(caller(AnalyticsCatalogRoles.ADMIN), action(ApproveSensitivityChange::class.java))
            .assert().isInstanceOf(Authorization.Denied::class.java)
        authorizer.authorize(caller(AnalyticsCatalogRoles.APPROVER), action(ApproveSensitivityChange::class.java))
            .assert().isEqualTo(Authorization.Allowed)
        authorizer.authorize(caller(AnalyticsCatalogRoles.APPROVER), action(DraftSource::class.java))
            .assert().isInstanceOf(Authorization.Denied::class.java)
        // An editor (an analyst) drafts, revises and reviews; marking reviewed is an approver's or an admin's.
        authorizer.authorize(caller(AnalyticsCatalogRoles.EDITOR), action(DraftSource::class.java))
            .assert().isEqualTo(Authorization.Allowed)
        authorizer.authorize(caller(AnalyticsCatalogRoles.EDITOR), action(MarkSourceReviewed::class.java))
            .assert().isInstanceOf(Authorization.Denied::class.java)
        authorizer.authorize(caller(AnalyticsCatalogRoles.APPROVER), action(MarkSourceReviewed::class.java))
            .assert().isEqualTo(Authorization.Allowed)
        authorizer.authorize(caller(AnalyticsCatalogRoles.ADMIN), action(MarkSourceReviewed::class.java))
            .assert().isEqualTo(Authorization.Allowed)
        authorizer.authorize(caller(AnalyticsCatalogRoles.EDITOR), action(SyncSource::class.java))
            .assert().isInstanceOf(Authorization.Denied::class.java)
        authorizer.authorize(Caller.of(subject = "u", roles = null), action(DraftSource::class.java))
            .assert().isInstanceOf(Authorization.Denied::class.java)
        (authorizer.authorize(Caller.ANONYMOUS, action(DraftSource::class.java)) as Authorization.Denied)
            .message.assert().startsWith("An anonymous caller")

        // Distribution commands belong to editors and admins, never viewers or approvers.
        val datasetRef = AnalyticsCatalogContract.Dataset.TYPE.ref("t", "shop.orders")
        fun datasetAction(type: Class<*>) = CommandAction.of(
            CommandType.of(
                "${AnalyticsCatalogContext.NAME}.${AnalyticsCatalogContract.Dataset.NAME}.${type.simpleName}",
                type,
            ),
            datasetRef,
            Scope.NONE,
            Creation.NONE,
        )
        listOf(ConfigureDatasetDistribution::class.java, PromoteDatasetChannel::class.java).forEach { cmd ->
            authorizer.authorize(caller(AnalyticsCatalogRoles.EDITOR), datasetAction(cmd))
                .assert().isEqualTo(Authorization.Allowed)
            authorizer.authorize(caller(AnalyticsCatalogRoles.ADMIN), datasetAction(cmd))
                .assert().isEqualTo(Authorization.Allowed)
            authorizer.authorize(caller(AnalyticsCatalogRoles.VIEWER), datasetAction(cmd))
                .assert().isInstanceOf(Authorization.Denied::class.java)
            authorizer.authorize(caller(AnalyticsCatalogRoles.APPROVER), datasetAction(cmd))
                .assert().isInstanceOf(Authorization.Denied::class.java)
        }
    }

    @Test
    fun `the catalog's own models should be read by its roles, its datasets by anyone`(): Unit = runBlocking {
        val role = AnalyticsCatalogReaderRole()
        fun read(ref: QueryModelRef) = ReadAction.of(ref, QueryType.LIST, QueryEntry.HTTP)
        val sources = read(QueryModelRef.Snapshot(AggregateType(AnalyticsCatalogContext.NAME, "x")))
        role.authorize(caller(AnalyticsCatalogRoles.VIEWER), sources).assert().isEqualTo(Authorization.Allowed)
        listOf(caller(), caller("other"), Caller.of(subject = "u", roles = null)).forEach { reader ->
            val refused = role.authorize(reader, sources) as Authorization.Denied
            // The read is right, the caller may not make it (UI-35).
            refused.code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
            refused.message.assert().contains("reads no source")
        }
        // A published dataset is the data plane's: its readers need no catalog role.
        role.authorize(caller("other"), read(QueryModelRef.Dataset(DatasetName.of(AnalyticsCatalogContext.NAME, "x"))))
            .assert().isEqualTo(Authorization.Allowed)
        role.authorize(caller("other"), read(QueryModelRef.Snapshot(AggregateType("shop", "x"))))
            .assert().isEqualTo(Authorization.Allowed)
    }
}
