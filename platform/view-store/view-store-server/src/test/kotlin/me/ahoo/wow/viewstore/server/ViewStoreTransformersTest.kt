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
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.decide.RejectedException
import me.ahoo.wow.api.decide.RequestFacts
import me.ahoo.wow.runtime.admission.CommandInput
import me.ahoo.wow.runtime.admission.CommandTransformer
import me.ahoo.wow.viewstore.api.preferences.SetViewPreferences
import me.ahoo.wow.viewstore.api.wording.ClearDatasetWording
import me.ahoo.wow.viewstore.api.wording.SetDatasetWording
import me.ahoo.wow.viewstore.domain.ScopedIds
import me.ahoo.wow.viewstore.domain.ViewStoreRejections
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The derived ids of the preferences and the wording: from the owner, the application, what they are for and the
 * caller's space when it names one.
 */
class ViewStoreTransformersTest {
    private val alice = Caller.of(scope = Scope(ownerId = "alice"))

    private fun CommandTransformer.target(
        body: Any,
        app: String?,
        named: String? = null,
        caller: Caller = alice,
    ): String? {
        val headers = app?.let { mapOf(RequestFacts.APP_ID to it) }.orEmpty()
        val input = CommandInput.of(this.input, body, named, headers, "request-1", caller)
        return runBlocking { transform(input) }.aggregateId
    }

    @Test
    fun `the preferences and the wording should be sent to their derived ids, whatever the request names`() {
        PreferencesTarget().target(SetViewPreferences("orders"), "console", named = "someone-else").assert()
            .isEqualTo(ScopedIds.preferences(alice.tenantId, "alice", "console", "orders"))
        WordingTarget().target(SetDatasetWording("sales"), "console").assert()
            .isEqualTo(ScopedIds.wording(alice.tenantId, "console", "sales"))
        WordingClearTarget().target(ClearDatasetWording("sales"), " console ").assert()
            .isEqualTo(ScopedIds.wording(alice.tenantId, "console", "sales"))
    }

    @Test
    fun `a caller in a space should be sent to the ids of its space (#8976)`() {
        val inA = Caller.of(scope = Scope(ownerId = "alice", spaceId = "space-a"))
        PreferencesTarget().target(SetViewPreferences("orders"), "console", caller = inA).assert()
            .isEqualTo(ScopedIds.preferences(inA.tenantId, "alice", "console", "orders", "space-a"))
            .isNotEqualTo(ScopedIds.preferences(inA.tenantId, "alice", "console", "orders"))
        WordingTarget().target(SetDatasetWording("sales"), "console", caller = inA).assert()
            .isEqualTo(ScopedIds.wording(inA.tenantId, "console", "sales", "space-a"))
        WordingClearTarget().target(ClearDatasetWording("sales"), "console", caller = inA).assert()
            .isEqualTo(ScopedIds.wording(inA.tenantId, "console", "sales", "space-a"))
    }

    @Test
    fun `without an application creating commands derive nothing and clear rejects with app-required (#9368)`() {
        PreferencesTarget().target(SetViewPreferences("orders"), null).assert().isNull()
        WordingTarget().target(SetDatasetWording("sales"), " ").assert().isNull()
        for (app in listOf(null, " ")) {
            val rejected = assertThrows<RejectedException> {
                WordingClearTarget().target(ClearDatasetWording("sales"), app)
            }
            rejected.rejection.code.assert().isEqualTo(ViewStoreRejections.APP_REQUIRED)
        }
    }
}
