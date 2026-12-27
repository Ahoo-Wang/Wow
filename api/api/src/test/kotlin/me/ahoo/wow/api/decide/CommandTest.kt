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

package me.ahoo.wow.api.decide

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.caller.Operator
import org.junit.jupiter.api.Test

class CommandTest {
    private val ref = AggregateType("sales", "order").ref("tenant", "o-1")

    @Test
    fun `a command has no scope and no causation unless admission gives them`() {
        val command = Command("c-1", "r-1", ref, "body")
        command.scope.assert().isEqualTo(Scope.NONE)
        command.causation.assert().isNull()
        command.headers.assert().isEmpty()
    }

    @Test
    fun `a scope's present parts are not blank`() {
        Scope("owner", null).ownerId.assert().isEqualTo("owner")
        Scope(null, "space").spaceId.assert().isEqualTo("space")
        assertThrownBy<IllegalArgumentException> { Scope(ownerId = " ") }
        assertThrownBy<IllegalArgumentException> { Scope(spaceId = "") }
    }

    @Test
    fun `the recorded caller acts in the aggregate's tenant and the command's scope, as its operator`() {
        val scope = Scope(ownerId = "alice", spaceId = "s-1")
        val command = Command("c-3", "r-3", ref, "body", scope = scope, operator = Operator.of("alice", "tenant"))
        command.recordedCaller.assert().isEqualTo(Caller.of("tenant", scope, subject = "alice", rolesKnown = false))
        command.recordedCaller.attributes.assert().isEmpty()
        command.recordedCaller.rolesKnown.assert().isFalse()
    }

    @Test
    fun `an operator acting in another tenant is recorded in the aggregate's, not its own`() {
        val scope = Scope(ownerId = "bob")
        val admin = Operator.of("admin", "headquarters", actedElsewhere = true)
        val command = Command("c-4", "r-4", ref, "body", scope = scope, operator = admin)
        command.recordedCaller.apply {
            tenantId.assert().isEqualTo("tenant")
            this.scope.assert().isEqualTo(scope)
            subject.assert().isEqualTo("admin")
            crossScope.assert().isFalse()
        }
    }

    @Test
    fun `the recorded caller is never a service identity, names no reserved subject, and is anonymous without one`() {
        // A command no end user sent, a service's own or a timer's, records no subject: a caller that is no service
        // carries no reserved one (#7642), in any letter case. Its operator stays on the command.
        val billing = Command("c-5", "r-5", ref, "body", operator = Operator.of("service:billing", "tenant"))
        billing.recordedCaller.subject.assert().isNull()
        billing.recordedCaller.service.assert().isFalse()
        billing.operator!!.id.assert().isEqualTo("service:billing")
        Command("c-6", "r-6", ref, "body", operator = Operator.system("timer", "tenant")).recordedCaller.apply {
            subject.assert().isNull()
            service.assert().isFalse()
            tenantId.assert().isEqualTo("tenant")
        }
        Command("c-8", "r-8", ref, "body", operator = Operator.of("SYSTEM:timer", "tenant")).recordedCaller.subject
            .assert().isNull()
        // A subject that only begins as a reserved one does not.
        Command("c-9", "r-9", ref, "body", operator = Operator.of("services-team", "tenant")).recordedCaller.subject
            .assert().isEqualTo("services-team")
        Command("c-7", "r-7", ref, "body").recordedCaller.apply {
            subject.assert().isNull()
            tenantId.assert().isEqualTo("tenant")
            scope.assert().isEqualTo(Scope.NONE)
        }
    }

    @Test
    fun `the recorded caller reaches the whole tenant only where the command does`() {
        fun recorded(scope: Scope = Scope.NONE, caller: Caller? = null, causation: Causation? = null) =
            Command("c-10", "r-10", ref, "body", scope = scope, caller = caller, causation = causation)
                .recordedCaller.tenantLevel
        val derived = Causation("root", "sales.order/tenant/o-1@3")
        // The server's own code derived it, or its caller reaches the tenant.
        recorded(causation = derived).assert().isTrue()
        recorded(caller = Caller.of("tenant", subject = "clerk", tenantLevel = true)).assert().isTrue()
        recorded(caller = Caller.of("tenant", subject = "admin", crossScope = true)).assert().isTrue()
        recorded(caller = Caller.ofService("billing", "tenant")).assert().isTrue()
        // No caller at all, or one that states nothing.
        recorded().assert().isFalse()
        recorded(caller = Caller.of("tenant", subject = "guest")).assert().isFalse()
        // Acting for an owner reads as that owner, even when command.scope narrowed to Scope.NONE on a TENANT type.
        recorded(Scope("alice"), causation = derived).assert().isFalse()
        recorded(Scope("alice"), caller = Caller.of("tenant", subject = "admin", crossScope = true)).assert().isTrue()
        val alice = Caller.of("tenant", Scope("alice"), subject = "alice")
        Command(
            "c-11",
            "r-11",
            ref,
            "body",
            scope = Scope.NONE,
            caller = alice,
            operator = Operator.of("alice", "tenant"),
        ).recordedCaller.assert().isEqualTo(Caller.of("tenant", Scope("alice"), subject = "alice", rolesKnown = false))
        val adminAsOwnOwner = Caller.of("tenant", Scope("admin"), subject = "admin", crossScope = true)
        Command(
            "c-12",
            "r-12",
            ref,
            "body",
            scope = Scope.NONE,
            caller = adminAsOwnOwner,
            operator = Operator.of("admin", "tenant"),
        ).recordedCaller.assert().isEqualTo(Caller.of("tenant", Scope("admin"), subject = "admin", rolesKnown = false))
        val clerk = Caller.of("tenant", subject = "clerk", tenantLevel = true)
        Command(
            "c-13",
            "r-13",
            ref,
            "body",
            scope = Scope("alice"),
            caller = clerk,
            operator = Operator.of("clerk", "tenant"),
        ).recordedCaller.assert()
            .isEqualTo(Caller.of("tenant", Scope.NONE, subject = "clerk", tenantLevel = true, rolesKnown = false))
    }

    @Test
    fun `a causation names its root and its direct upstream`() {
        val causation = Causation("root", "sales.order/tenant/o-1@3")
        Command("c-2", "r-2", ref, "body", causation = causation).causation.assert().isEqualTo(causation)
        assertThrownBy<IllegalArgumentException> { Causation(" ", "upstream") }
        assertThrownBy<IllegalArgumentException> { Causation("root", "") }
    }
}
