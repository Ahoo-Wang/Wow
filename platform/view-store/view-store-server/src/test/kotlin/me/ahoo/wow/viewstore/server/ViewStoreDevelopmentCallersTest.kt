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
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.wire.DevelopmentHeaders.APP
import me.ahoo.wow.api.wire.DevelopmentHeaders.OWNER
import me.ahoo.wow.api.wire.DevelopmentHeaders.ROLES
import me.ahoo.wow.api.wire.DevelopmentHeaders.TENANT
import me.ahoo.wow.api.wire.DevelopmentHeaders.USER
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.spring.boot.security.DevelopmentCallerResolver
import me.ahoo.wow.viewstore.api.ViewStoreContext
import org.junit.jupiter.api.Test
import org.springframework.mock.web.reactive.function.server.MockServerRequest

/**
 * The view store's callers in development: the host's, from the `Wow-*` identity headers, with the application the
 * request names, behind the reserved scopes `Wow-Scope` opens.
 */
@OptIn(InternalWowApi::class)
class ViewStoreDevelopmentCallersTest {
    private val callers = ReservedScopeCallers(DevelopmentCallerResolver())

    private fun resolve(vararg headers: Pair<String, String>): Caller {
        val request = MockServerRequest.builder().apply { headers.forEach { (name, value) -> header(name, value) } }
            .build()
        return runBlocking { callers.resolve(request)!! }
    }

    @Test
    fun `a user should be an owner-level caller of its tenant, with its roles and application`() {
        val caller = resolve(
            USER to " alice ",
            OWNER to "alice",
            TENANT to "t1",
            ROLES to " a, ,b ",
            APP to "console",
        )
        caller.tenantId.assert().isEqualTo("t1")
        caller.scope.assert().isEqualTo(Scope(ownerId = "alice"))
        caller.subject.assert().isEqualTo("alice")
        caller.crossScope.assert().isFalse()
        caller.roles.assert().containsExactly("a", "b")
        caller.attributes.assert().isEqualTo(mapOf(Caller.APP to listOf("console")))
    }

    @Test
    fun `blank headers should name nobody, in the default tenant, without roles or application`() {
        resolve(USER to " ", TENANT to " ", ROLES to " , ", APP to " ")
            .assert().isEqualTo(Caller.ANONYMOUS)
        resolve(APP to "console").attributes.assert()
            .isEqualTo(mapOf(Caller.APP to listOf("console")))
    }

    @Test
    fun `only a reserved scope should become the caller's owner, and none should make it cross-scope (#7333)`() {
        resolve(
            USER to "bob",
            OWNER to "bob",
            ROLES to "a, b",
            WowHeaders.SCOPE to """owner="(shared)"""",
        ).let { caller ->
            caller.scope.assert().isEqualTo(Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID))
            caller.subject.assert().isEqualTo("bob")
            caller.roles.assert().containsExactly("a", "b")
            // The target is the service's to grant: no reach, and the caller's own tenant.
            caller.crossScope.assert().isFalse()
            caller.tenantId.assert().isEqualTo(Caller.DEFAULT_TENANT)
        }
        // The anonymous caller of development names the reserved owners too, and reaches nothing more.
        resolve(WowHeaders.SCOPE to """tenant="(platform)", owner="(system)"""").let { caller ->
            caller.scope.assert().isEqualTo(Scope(ownerId = ViewStoreContext.SYSTEM_OWNER_ID))
            caller.crossScope.assert().isFalse()
            caller.tenantId.assert().isEqualTo(Caller.DEFAULT_TENANT)
        }
        listOf(
            """owner="bob"""",
            """owner="(system)"""",
            """tenant="(platform)", owner="(shared)"""",
            "owner="
        ).forEach {
            resolve(USER to "alice", OWNER to "alice", WowHeaders.SCOPE to it).scope.assert().describedAs(it)
                .isEqualTo(Scope("alice"))
        }
        ViewStoreRoles.RESERVED.assert().containsExactlyInAnyOrder(ViewStoreRoles.SHARED, ViewStoreRoles.SYSTEM)
    }

    /**
     * The resolver asks the rule admission decides with (`ReservedTargets.reserves`, #7564): a reserved owner is the same
     * whether or not the header writes the tenant that is the caller's own, and a tenant of another is the reserved one
     * only as named.
     */
    @Test
    fun `a reserved owner should become the caller's owner whether or not its own tenant is written (#7564)`() {
        val shared = """tenant="${Caller.DEFAULT_TENANT}", owner="(shared)""""
        resolve(USER to "bob", OWNER to "bob", WowHeaders.SCOPE to shared).scope.assert()
            .isEqualTo(Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID))
        resolve(USER to "admin", OWNER to "admin", TENANT to "(platform)", WowHeaders.SCOPE to """owner="(system)"""")
            .scope.assert().isEqualTo(Scope(ownerId = ViewStoreContext.SYSTEM_OWNER_ID))
        // The caller's own place, written in full: its own owner, which is (shared) already.
        resolve(USER to "viewer", OWNER to "(shared)", WowHeaders.SCOPE to shared).scope.assert()
            .isEqualTo(Scope(ownerId = ViewStoreContext.SHARED_OWNER_ID))
        resolve(USER to "alice", OWNER to "alice", WowHeaders.SCOPE to """tenant="t2", owner="(shared)"""").scope
            .assert().isEqualTo(Scope("alice"))
    }

    @Test
    fun `a spaced caller naming a reserved owner should keep its own space and never adopt another (#9307)`() {
        val aliceInA = Caller.of(
            tenantId = Caller.DEFAULT_TENANT,
            scope = Scope("alice", "space-a"),
            subject = "alice",
        )
        val spacedCallers = ReservedScopeCallers { aliceInA }
        fun resolveSpaced(scopeHeader: String): Caller {
            val request = MockServerRequest.builder().header(WowHeaders.SCOPE, scopeHeader).build()
            return runBlocking { spacedCallers.resolve(request)!! }
        }

        // Omitting space or naming own space preserves space-a.
        listOf(
            """owner="(shared)"""",
            """tenant="${Caller.DEFAULT_TENANT}", owner="(shared)"""",
            """owner="(shared)", space="space-a"""",
            """tenant="${Caller.DEFAULT_TENANT}", owner="(shared)", space="space-a"""",
        ).forEach { header ->
            resolveSpaced(header).scope.assert().describedAs(header)
                .isEqualTo(Scope(ViewStoreContext.SHARED_OWNER_ID, "space-a"))
        }
        // Naming another space is not reserved: caller keeps its own scope for admission to refuse.
        resolveSpaced("""owner="(shared)", space="space-b"""").scope.assert()
            .isEqualTo(Scope("alice", "space-a"))
        // Cross-tenant (platform)/(system) keeps spaceId = null, matching admission's ReservedTargets.scopeFor.
        resolveSpaced("""tenant="${ViewStoreContext.SYSTEM_TENANT_ID}", owner="${ViewStoreContext.SYSTEM_OWNER_ID}"""")
            .scope.assert().isEqualTo(Scope(ViewStoreContext.SYSTEM_OWNER_ID))
        // Same-tenant (platform) spaced caller naming owner="(system)" also keeps spaceId = null (explicitly tenanted target).
        val platformSpaced = Caller.of(
            tenantId = ViewStoreContext.SYSTEM_TENANT_ID,
            scope = Scope("admin", "space-a"),
            subject = "admin",
        )
        runBlocking {
            val request = MockServerRequest.builder()
                .header(WowHeaders.SCOPE, """owner="${ViewStoreContext.SYSTEM_OWNER_ID}"""")
                .build()
            ReservedScopeCallers { platformSpaced }.resolve(request)!!.scope.assert()
                .isEqualTo(Scope(ViewStoreContext.SYSTEM_OWNER_ID))
        }
        // Cross-scope spaced caller naming owner="(shared)" keeps spaceId = null, matching admission.
        val crossScopeSpaced = Caller.of(
            tenantId = Caller.DEFAULT_TENANT,
            scope = Scope("admin", "space-a"),
            subject = "admin",
            crossScope = true,
        )
        runBlocking {
            val request = MockServerRequest.builder()
                .header(WowHeaders.SCOPE, """owner="${ViewStoreContext.SHARED_OWNER_ID}"""")
                .build()
            ReservedScopeCallers { crossScopeSpaced }.resolve(request)!!.scope.assert()
                .isEqualTo(Scope(ViewStoreContext.SHARED_OWNER_ID))
        }
    }
}
