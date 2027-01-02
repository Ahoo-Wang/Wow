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

import me.ahoo.wow.analytics.catalog.api.AnalyticsCatalogContract
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.spi.auth.Authorization

/**
 * Who sends what to the analytics catalog: every command changes what the platform's datasets are built on, so only
 * the catalog's roles send them ([AnalyticsCatalogRoles]):
 *
 * - an analyst's work, `DraftSource`, `ReviseSource`, `ReviewSourceSensitivity`, and a dataset's `DraftDataset`,
 *   `ReviseDataset`, `PublishDataset`, `RollbackDataset` and `RetireDataset`, an [AnalyticsCatalogRoles.EDITOR] or an
 *   [AnalyticsCatalogRoles.ADMIN] (analysts run their own wide tables);
 * - `MarkSourceReviewed`, an [AnalyticsCatalogRoles.APPROVER] or an [AnalyticsCatalogRoles.ADMIN];
 * - `ApproveSensitivityChange`, the privileged review of a lower protection, `ApproveSource` and a
 *   dataset's `ApproveDatasetPublication` and `RefuseDatasetPublication`, only an
 *   [AnalyticsCatalogRoles.APPROVER];
 * - every other command of the catalog, and the framework's own system commands (`wow.*`), an
 *   [AnalyticsCatalogRoles.ADMIN]. The catalog's own `SyncSource`, `RecompileDataset` and `DropDatasetViews` are
 *   internal commands (`@InternalCommand`) its watcher (as an administrator), its recompilation saga and a retirement's
 *   schedule send in process: the public port serves none of their routes, and a service calling them on the internal
 *   port has no catalog role.
 *
 * It steps aside when CoSec decides (`wow.cosec.authorizer.enabled`, its policies alone); otherwise the catalog's
 * roles decide: the catalog asks this authorizer only without CoSec's.
 */
class AnalyticsCatalogAuthorizer : CommandAuthorizer {
    /** It decides Wow's operational commands: an [AnalyticsCatalogRoles.ADMIN] sends them, as every system command. */
    override val decidesOperational: Boolean get() = true

    override suspend fun authorize(caller: Caller, action: CommandAction): Authorization {
        val needed = ROLES[action.type.name] ?: setOf(AnalyticsCatalogRoles.ADMIN)
        return if (caller.roles?.any { it in needed } == true) {
            Authorization.Allowed
        } else {
            Authorization.Denied.of(
                "${caller.subject ?: "An anonymous caller"} may not ${action.type.name}: it needs one of $needed."
            )
        }
    }

    companion object {
        private val EDITORS = setOf(AnalyticsCatalogRoles.EDITOR, AnalyticsCatalogRoles.ADMIN)

        /** The roles that may send each command of the catalog, by its type's name; admin else. */
        @JvmField
        val ROLES: Map<String, Set<String>> = mapOf(
            AnalyticsCatalogContract.Source.Commands.DRAFT_SOURCE to EDITORS,
            AnalyticsCatalogContract.Source.Commands.REVISE_SOURCE to EDITORS,
            AnalyticsCatalogContract.Source.Commands.REVIEW_SOURCE_SENSITIVITY to EDITORS,
            AnalyticsCatalogContract.Source.Commands.MARK_SOURCE_REVIEWED to
                setOf(AnalyticsCatalogRoles.APPROVER, AnalyticsCatalogRoles.ADMIN),
            AnalyticsCatalogContract.Source.Commands.APPROVE_SENSITIVITY_CHANGE to
                setOf(AnalyticsCatalogRoles.APPROVER),
            AnalyticsCatalogContract.Source.Commands.APPROVE_SOURCE to setOf(AnalyticsCatalogRoles.APPROVER),
            AnalyticsCatalogContract.Dataset.Commands.DRAFT_DATASET to EDITORS,
            AnalyticsCatalogContract.Dataset.Commands.REVISE_DATASET to EDITORS,
            AnalyticsCatalogContract.Dataset.Commands.PUBLISH_DATASET to EDITORS,
            AnalyticsCatalogContract.Dataset.Commands.ROLLBACK_DATASET to EDITORS,
            AnalyticsCatalogContract.Dataset.Commands.RETIRE_DATASET to EDITORS,
            AnalyticsCatalogContract.Dataset.Commands.CONFIGURE_DATASET_DISTRIBUTION to EDITORS,
            AnalyticsCatalogContract.Dataset.Commands.PROMOTE_DATASET_CHANNEL to EDITORS,
            AnalyticsCatalogContract.Dataset.Commands.APPROVE_DATASET_PUBLICATION to
                setOf(AnalyticsCatalogRoles.APPROVER),
            AnalyticsCatalogContract.Dataset.Commands.REFUSE_DATASET_PUBLICATION to
                setOf(AnalyticsCatalogRoles.APPROVER),
        )
    }
}
