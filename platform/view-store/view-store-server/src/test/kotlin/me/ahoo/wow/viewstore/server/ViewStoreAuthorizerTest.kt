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
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.ledger.Ledger
import me.ahoo.wow.api.ledger.RetryParked
import me.ahoo.wow.api.ledger.SkipParked
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.schedule.EnableJob
import me.ahoo.wow.api.schedule.ScheduleJobs
import me.ahoo.wow.kernel.CommandType
import me.ahoo.wow.runtime.admission.CommandAction
import me.ahoo.wow.spi.auth.Authorization
import me.ahoo.wow.spi.snapshot.RebuildSnapshot
import me.ahoo.wow.spi.snapshot.SnapshotRebuilds
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.api.ViewStoreContract
import me.ahoo.wow.viewstore.api.preferences.SetViewPreferences
import me.ahoo.wow.viewstore.api.view.CreateView
import me.ahoo.wow.viewstore.api.view.RenameView
import me.ahoo.wow.viewstore.api.view.ShareView
import me.ahoo.wow.viewstore.api.wording.SetDatasetWording
import me.ahoo.wow.viewstore.domain.ViewStoreRejections
import org.junit.jupiter.api.Test

/** The view store's write rules (decision D92), with those of reviews R2.3-2 and R2.3-3. */
class ViewStoreAuthorizerTest {
    private val authorizer = ViewStoreAuthorizer()

    private fun rename(scope: Scope) = CommandAction.of(
        CommandType.of(ViewStoreContract.View.Commands.RENAME_VIEW, RenameView::class.java),
        ViewStoreContract.View.TYPE.ref("t1", "v-1"),
        scope,
        Creation.NONE,
    )

    private fun share(scope: Scope) = CommandAction.of(
        CommandType.of(ViewStoreContract.View.Commands.SHARE_VIEW, ShareView::class.java),
        ViewStoreContract.View.TYPE.ref("t1", "v-1"),
        scope,
        Creation.NONE,
    )

    private fun preferences(scope: Scope) = CommandAction.of(
        CommandType.of(
            ViewStoreContract.ViewPreferences.Commands.SET_VIEW_PREFERENCES,
            SetViewPreferences::class.java,
        ),
        ViewStoreContract.ViewPreferences.TYPE.ref("t1", "p-1"),
        scope,
        Creation.NONE,
    )

    private fun wording(scope: Scope) = CommandAction.of(
        CommandType.of(
            ViewStoreContract.DatasetWording.Commands.SET_DATASET_WORDING,
            SetDatasetWording::class.java,
        ),
        ViewStoreContract.DatasetWording.TYPE.ref("t1", "w-1"),
        scope,
        Creation.NONE,
    )

    private fun create(scope: Scope) = CommandAction.of(
        CommandType.of(ViewStoreContract.View.Commands.CREATE_VIEW, CreateView::class.java),
        ViewStoreContract.View.TYPE.ref("t1", "v-1"),
        scope,
        Creation.REQUIRED,
    )

    /** Wow's operational commands, by name. */
    @OptIn(InternalWowApi::class) // The snapshot rebuild's class is Wow's own.
    private val operational: Map<String, CommandAction> = listOf(
        CommandType.of(ScheduleJobs.ENABLE_JOB, EnableJob::class.java),
        CommandType.of(SnapshotRebuilds.REBUILD_SNAPSHOT, RebuildSnapshot::class.java),
        CommandType.of(Ledger.RETRY_PARKED, RetryParked::class.java),
        CommandType.of(Ledger.SKIP_PARKED, SkipParked::class.java),
        CommandType.of(Ledger.READ, Any::class.java),
    ).associate {
        it.name to CommandAction.of(it, ViewStoreContract.View.TYPE.ref("t1", "v-1"), Scope.NONE, Creation.NONE)
    }

    /** A caller in the application [app], or in none when it is null. */
    private fun caller(
        owner: String?,
        vararg roles: String,
        space: String? = null,
        app: String? = Who.APP,
    ) = Caller.of(
        tenantId = "t1",
        scope = Scope(ownerId = owner, spaceId = space),
        subject = owner,
        crossScope = true,
        attributes = app?.let { mapOf(Caller.APP to listOf(it)) }.orEmpty(),
        roles = roles.toList(),
    )

    private fun allowed(caller: Caller, action: CommandAction): Boolean =
        runBlocking { authorizer.authorize(caller, action) } is Authorization.Allowed

    @Test
    fun `a write that acts as no owner should be refused whatever the caller's roles`() {
        val tenantLevel = caller(null, ViewStoreRoles.SHARED_WRITER, ViewStoreRoles.SYSTEM_WRITER)
        allowed(tenantLevel, rename(Scope.NONE)).assert().isFalse()
        allowed(caller("alice"), rename(Scope.NONE)).assert().isFalse()
        allowed(caller("alice"), rename(Scope(ownerId = "alice"))).assert().isTrue()
        allowed(caller("alice"), rename(Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID))).assert().isFalse()
        allowed(
            caller("alice").toBuilder().roles(null).build(),
            rename(Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID)),
        ).assert().isFalse()
        allowed(
            caller("carol", ViewStoreRoles.SHARED_WRITER),
            rename(Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID)),
        ).assert().isTrue()
    }

    @Test
    fun `preferences should be written in the caller's own scope alone`() {
        val admin = caller("admin", ViewStoreRoles.SHARED_WRITER)
        allowed(admin, preferences(Scope(ownerId = "admin"))).assert().isTrue()
        // The transformer derived the id from the admin's own owner: written as (shared), it would be the wrong one.
        allowed(admin, preferences(Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID))).assert().isFalse()
        // The dev callers act as (shared) with that owner as their own.
        val shared = caller(ViewStoreContext.SHARED_OWNER_ID, ViewStoreRoles.SHARED_WRITER)
        allowed(shared, preferences(Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID))).assert().isTrue()
    }

    private fun denied(caller: Caller, action: CommandAction): Authorization.Denied =
        runBlocking { authorizer.authorize(caller, action) } as Authorization.Denied

    private fun refusal(caller: Caller, action: CommandAction): String = denied(caller, action).message

    @Test
    fun `preferences written as no owner, or by a caller without one, should be refused naming the missing owner`() {
        refusal(caller("alice", ViewStoreRoles.SHARED_WRITER), preferences(Scope.NONE)).assert()
            .contains("as no owner")
            .contains("own owner (alice)")
        val tenantLevel = caller(null, ViewStoreRoles.SHARED_WRITER, ViewStoreRoles.SYSTEM_WRITER)
        refusal(tenantLevel, preferences(Scope(ownerId = "alice"))).assert()
            .contains("An anonymous caller may not")
            .contains("as alice")
            .contains("own owner (none)")
    }

    @Test
    fun `preferences and a wording should be written in the caller's own space alone (#8976)`() {
        val inA = caller("alice", ViewStoreRoles.SHARED_WRITER, space = "space-a")
        allowed(inA, preferences(Scope("alice", "space-a"))).assert().isTrue()
        allowed(inA, wording(Scope(spaceId = "space-a"))).assert().isTrue()
        refusal(inA, preferences(Scope("alice", "space-b"))).assert()
            .contains("alice may not")
            .contains("in space-b")
            .contains("own space (space-a)")
        refusal(inA, wording(Scope.NONE)).assert().contains("in no space").contains("own space (space-a)")
        refusal(caller("alice", ViewStoreRoles.SHARED_WRITER), wording(Scope(spaceId = "space-a"))).assert()
            .contains("own space (none)")
        // A view's space is the default rule's, which this rule does not narrow for a cross-scope caller.
        allowed(inA, rename(Scope("alice", "space-b"))).assert().isTrue()
        // A non-cross-scope caller confined to a space writes views in its own space alone (#9307).
        val confinedInA = Caller.of(
            tenantId = "t1",
            scope = Scope(ownerId = "alice", spaceId = "space-a"),
            subject = "alice",
            crossScope = false,
            attributes = mapOf(Caller.APP to listOf(Who.APP)),
            roles = listOf(ViewStoreRoles.SHARED_WRITER),
        )
        allowed(confinedInA, rename(Scope(ViewStoreContext.SHARED_OWNER_ID, "space-a"))).assert().isTrue()
        refusal(confinedInA, rename(Scope(ViewStoreContext.SHARED_OWNER_ID))).assert()
            .contains("in no space")
            .contains("space (space-a)")
        refusal(confinedInA, rename(Scope(ViewStoreContext.SHARED_OWNER_ID, "space-b"))).assert()
            .contains("in space-b")
            .contains("space (space-a)")
        val confinedSystemWriter = Caller.of(
            tenantId = ViewStoreContext.SYSTEM_TENANT_ID,
            scope = Scope(ownerId = "admin", spaceId = "space-a"),
            subject = "admin",
            crossScope = false,
            attributes = mapOf(Caller.APP to listOf(Who.APP)),
            roles = listOf(ViewStoreRoles.SYSTEM_WRITER),
        )
        allowed(confinedSystemWriter, rename(Scope(ViewStoreContext.SYSTEM_OWNER_ID))).assert().isTrue()
    }

    @Test
    fun `a write that acts as no owner should be refused before the roles are consulted`() {
        val tenantLevel = caller(null, ViewStoreRoles.SHARED_WRITER, ViewStoreRoles.SYSTEM_WRITER)
        refusal(tenantLevel, rename(Scope.NONE)).assert().contains("and this one names none")
        refusal(caller("alice"), rename(Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID))).assert()
            .contains("it needs ${ViewStoreRoles.SHARED_WRITER}")
    }

    @Test
    fun `sharing a personal view should need the role that writes the shared owner, though it is sent as its user`() {
        // The saga moves the view to (shared) with a derived command, which no authorizer checks: the share is where
        // publishing to the tenant's shared list is decided (#6920).
        val mine = Scope(ownerId = "alice")
        allowed(caller("alice"), share(mine)).assert().isFalse()
        refusal(caller("alice"), share(mine)).assert().contains("it needs ${ViewStoreRoles.SHARED_WRITER}")
        allowed(caller("alice", ViewStoreRoles.SHARED_WRITER), share(mine)).assert().isTrue()
        // A user's other writes of its own views need no role.
        allowed(caller("alice"), rename(mine)).assert().isTrue()
        // A reserved owner's share takes that owner's role, as its other writes: a stored system view's share reaches
        // the view, which refuses it as read-only.
        val system = Scope(ownerId = ViewStoreContext.SYSTEM_OWNER_ID)
        allowed(caller("admin", ViewStoreRoles.SYSTEM_WRITER), share(system)).assert().isTrue()
    }

    @Test
    fun `a write without an application should be refused as the domain refuses it`() {
        val shared = Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID)
        for (app in listOf(null, "", "  ")) {
            val alice = caller("alice", app = app)
            val carol = caller("carol", ViewStoreRoles.SHARED_WRITER, app = app)
            val refusals = mapOf(
                "a view" to denied(alice, rename(Scope(ownerId = "alice"))),
                "a view shared" to denied(carol, share(Scope(ownerId = "carol"))),
                "a shared view" to denied(carol, rename(shared)),
                "preferences" to denied(alice, preferences(Scope(ownerId = "alice"))),
                "a wording" to denied(carol, wording(Scope.NONE)),
            )
            for ((what, refusal) in refusals) {
                refusal.code.assert().describedAs("$what in [$app]").isEqualTo(ViewStoreRejections.APP_REQUIRED)
                refusal.message.assert().describedAs("$what in [$app]")
                    .isEqualTo("The request's CoSec scope has no application.")
            }
        }
    }

    @Test
    fun `a refusal of the scope or the role should come before that of a missing application`() {
        val alice = caller("alice", app = null)
        val carol = caller("carol", ViewStoreRoles.SHARED_WRITER, app = null)
        val refusals = mapOf(
            "a view of no owner" to denied(alice, rename(Scope.NONE)),
            "another owner's preferences" to denied(alice, preferences(Scope(ownerId = "bob"))),
            "another space's preferences" to denied(alice, preferences(Scope("alice", "space-b"))),
            "another space's wording" to denied(carol, wording(Scope(spaceId = "space-b"))),
            "a shared view without the role" to
                denied(alice, rename(Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID))),
            "a system view without the role" to
                denied(carol, rename(Scope(ownerId = ViewStoreContext.SYSTEM_OWNER_ID))),
            "a share without the role" to denied(alice, share(Scope(ownerId = "alice"))),
            "a wording without the role" to denied(alice, wording(Scope.NONE)),
        )
        for ((what, refusal) in refusals) {
            refusal.code.assert().describedAs(what).isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
    }

    @Test
    fun `an operational command should need the system writer's role, and no application`() {
        for ((name, action) in operational) {
            action.isOperational.assert().describedAs(name).isTrue()
            allowed(caller("admin", ViewStoreRoles.SYSTEM_WRITER, app = null), action).assert()
                .describedAs(name).isTrue()
            denied(caller("alice", app = null), action).code.assert().describedAs(name)
                .isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        }
    }

    @Test
    fun `a service's call on a personal view should not need an application of the service's own`() {
        // The call's facts name the application, which the domain checks: the service identity itself has none.
        val service = Caller.ofService("orders-service")
        service.app.assert().isNull()
        val alices = Scope(ownerId = "alice")
        allowed(service, create(alices)).assert().isTrue()
        allowed(service, rename(alices)).assert().isTrue()
        // The exemption is of the application alone: the role a write needs is still asked of a service.
        denied(service, share(alices)).code.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
        // A user whose subject merely reads like a service's is not one.
        denied(caller("orders-service", app = null), rename(Scope(ownerId = "orders-service"))).code.assert()
            .isEqualTo(ViewStoreRejections.APP_REQUIRED)
    }
}
