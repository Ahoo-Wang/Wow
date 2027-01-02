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

import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.lifecycle.TransferOwner
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.commandIs
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.api.ViewStoreContract
import me.ahoo.wow.viewstore.api.view.ShareView
import me.ahoo.wow.viewstore.domain.ViewApps
import me.ahoo.wow.viewstore.domain.ViewStoreRejections

/**
 * Who writes what in the view store, the 9.x gateway's write rules:
 *
 * - `wow.lifecycle.TransferOwner` is never sent over HTTP: an owner changes only by sharing or claiming, which the view
 *   decides and its saga carries out.
 * - Wow's operational commands (a scheduled job's, the snapshot rebuild, an operator's action on a parked entry) need
 *   [ViewStoreRoles.SYSTEM_WRITER], the platform's administrator of the stored system views, whatever scope they name.
 * - The owner `(shared)`'s writes (a shared view's save, rename, delete and claim; shared preferences) need
 *   [ViewStoreRoles.SHARED_WRITER], as the dataset wording, the whole tenant's, does. So does sharing a personal view
 *   ([ShareView]): sent as its user, it publishes the view to the tenant's shared list, the owner `(shared)` the
 *   saga moves it to, which a derived command is not checked against.
 * - The owner `(system)`'s writes need [ViewStoreRoles.SYSTEM_WRITER].
 * - A user writes its own views; the kernel keeps it to them.
 * - A write in a scope without an owner is refused: a tenant-level caller or a `Wow-Scope` naming no owner
 *   (`owner=?0`) would reach every owner's views and preferences, the reserved owners' among them, without the roles
 *   above; an unstated ownerless caller reaches only ownerless records and is refused here because every write acts as
 *   an owner.
 * - Preferences are written in the caller's own scope alone: [PreferencesTarget] derives their id
 *   from the caller's owner, as a transformer does not see the scope `Wow-Scope` targets, so a caller acting as
 *   another owner would write preferences of the wrong id. The callers of [ReservedScopeCallers] act as `(shared)` with
 *   that owner as their own, so they are not affected; a CoSec administrator writes the shared preferences once the
 *   transformers see the target scope.
 * - Preferences and a wording are written in the caller's own space alone, as [PreferencesTarget] and the wording's
 *   targets derive their ids from it (#8976): a cross-scope caller's `Wow-Scope` naming another space would write
 *   under an id the domain does not derive.
 * - Every write is made in an application ([ViewApps.appOf]). A caller without one is refused with
 *   `view-store.app-required`, after the scope and role checks above and before the aggregate is loaded, so the answer
 *   is the same whether or not the aggregate exists. Two are exempt from this check of the caller: an operational
 *   command, which needs no application, and a service identity ([Caller.service]), whose call carries its application
 *   in the call's facts, which the domain checks.
 */
class ViewStoreAuthorizer : CommandAuthorizer {
    /** It decides Wow's operational commands: [ViewStoreRoles.SYSTEM_WRITER] sends them. */
    override val decidesOperational: Boolean get() = true

    override suspend fun authorize(caller: Caller, action: CommandAction): Authorization {
        refusal(caller, action)?.let { return Authorization.Denied.of(it) }
        val role = roleOf(action)
        return when {
            role != null && caller.hasRole(role) != true ->
                Authorization.Denied.of("${nameOf(caller)} may not ${action.type.name}: it needs $role.")

            !action.isOperational && !caller.service && ViewApps.appOf(caller) == null ->
                Authorization.Denied.of(APP_REQUIRED_MESSAGE, ViewStoreRejections.APP_REQUIRED)

            else -> Authorization.Allowed
        }
    }

    /** The role [action] needs, or null for a user's write of what is its own. */
    private fun roleOf(action: CommandAction): String? = when {
        action.isOperational -> ViewStoreRoles.SYSTEM_WRITER
        action.ref.type.name == ViewStoreContract.DatasetWording.NAME -> ViewStoreRoles.SHARED_WRITER
        action.scope.ownerId == ViewStoreContext.SHARED_OWNER_ID -> ViewStoreRoles.SHARED_WRITER
        action.scope.ownerId == ViewStoreContext.SYSTEM_OWNER_ID -> ViewStoreRoles.SYSTEM_WRITER
        // A user's own view shared: published to (shared) by the saga, whose move no authorizer checks (#6920).
        action.commandIs<ShareView>() -> ViewStoreRoles.SHARED_WRITER
        else -> null
    }

    /** Why [action] is refused to [caller] whatever its roles, or null when its roles decide. */
    private fun refusal(caller: Caller, action: CommandAction): String? = when {
        action.commandIs<TransferOwner>() -> "A view's owner changes only by sharing or claiming it."
        // An operational command acts on no owner's views: its role decides, whatever scope it names.
        action.isOperational -> null
        action.ref.type.name == ViewStoreContract.ViewPreferences.NAME && action.scope.ownerId != caller.scope.ownerId ->
            "${nameOf(caller)} may not ${action.type.name} as ${action.scope.ownerId ?: "no owner"}: preferences are " +
                "found by their caller's own owner (${caller.scope.ownerId ?: "none"}), so they are written in its " +
                "own scope alone."

        else -> spaceRefusal(caller, action) ?: ownerlessRefusal(caller, action)
    }

    private fun spaceRefusal(caller: Caller, action: CommandAction): String? = when {
        action.ref.type.name in SPACED && action.scope.spaceId != caller.scope.spaceId ->
            "${nameOf(caller)} may not ${action.type.name} in ${action.scope.spaceId ?: "no space"}: preferences " +
                "and a wording are found by their caller's own space (${caller.scope.spaceId ?: "none"}), so they " +
                "are written in it alone."

        // A non-cross-scope caller confined to a space stays in it for view writes too (#9307), even when invoked
        // outside HTTP (e.g. an in-process CommandClient naming a reserved target with spaceId = null).
        escapesOwnSpace(caller, action) ->
            "${nameOf(caller)} may not ${action.type.name} in ${action.scope.spaceId ?: "no space"}: a caller " +
                "confined to space (${caller.scope.spaceId}) writes in its own space alone."

        else -> null
    }

    private fun ownerlessRefusal(caller: Caller, action: CommandAction): String? =
        if (action.ref.type.name != ViewStoreContract.DatasetWording.NAME && action.scope.ownerId == null) {
            "${nameOf(caller)} may not ${action.type.name}: a write to the view store acts as an owner, a user or " +
                "${ViewStoreContext.SHARED_OWNER_ID} or ${ViewStoreContext.SYSTEM_OWNER_ID}, and this one names none."
        } else {
            null
        }

    private fun escapesOwnSpace(caller: Caller, action: CommandAction): Boolean {
        val ownSpace = caller.scope.spaceId ?: return false
        if (caller.crossScope || action.scope.spaceId == ownSpace) {
            return false
        }
        val isSystemView = action.ref.type.name == ViewStoreContract.View.NAME &&
            action.scope.ownerId == ViewStoreContext.SYSTEM_OWNER_ID
        return !isSystemView
    }

    private fun nameOf(caller: Caller): String = caller.subject ?: "An anonymous caller"

    private companion object {
        /** The aggregates whose ids the view store derives from the caller's space ([PreferencesTarget]). */
        val SPACED = setOf(ViewStoreContract.ViewPreferences.NAME, ViewStoreContract.DatasetWording.NAME)

        /** What [ViewApps.appRequired] says: the answer reads the same wherever a write is refused for it. */
        const val APP_REQUIRED_MESSAGE = "The request's CoSec scope has no application."
    }
}
