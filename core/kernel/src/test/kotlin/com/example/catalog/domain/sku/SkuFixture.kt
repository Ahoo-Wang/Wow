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

package com.example.catalog.domain.sku

import com.example.catalog.api.common.CommonApiValidator
import com.example.catalog.api.sku.CreateSku
import com.example.catalog.api.sku.unit.requireValidMeasureUnits
import com.example.catalog.domain.common.hold.Holds
import com.example.shared.core.DeliveryTime
import com.example.shared.core.Weight
import com.thirdparty.lib.ExternalLibraryGuards
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.thirdparty.ThirdPartyGuards
import java.net.URI
import java.time.LocalDate
import java.util.UUID
import kotlin.time.Duration

/** Aggregate state in a standard `:domain` package, paired with commands in `:api` (#8839). */
class SkuState(val id: String)

data class SkuCreated(val id: String)

private val decideActions: Map<String, (CreateSku) -> Unit> = mapOf(
    "api-validate" to { it.validate() },
    "api-validator" to { it.validateComposite() },
    "api-subpackage" to { requireValidMeasureUnits(0) },
    "api-common" to { CommonApiValidator.requireValidCode(" ") },
    "sibling-domain" to { Holds.requireHoldable(0) },
    "shared-org-vo" to { DeliveryTime(18, 9) },
    "shared-org-parse" to { Weight.parse("not-a-weight") },
    "api-check" to { it.failWithCheck() },
    "api-error" to { it.failWithError() },
    "sibling-domain-check" to { Holds.checkHoldInvariant() },
    "shared-org-error" to { Weight.brokenInvariant() },
    "jdk-uuid" to { UUID.fromString("not-a-uuid") },
    "jdk-uri" to { URI.create("://bad uri") },
    "jdk-local-date" to { LocalDate.parse("not-a-date") },
    "kotlin-duration" to { Duration.parse("not-a-duration") },
    "third-party-lib" to { ExternalLibraryGuards.requireInternal("secret-lib-token") },
    "wow-package-lib" to { ThirdPartyGuards.requireInsideLibrary("secret-wow-token") },
)

private val hookActions: Map<String, (CreateSku) -> Unit> = mapOf(
    "hook-api-validate" to { it.validate() },
    "hook-sibling-domain" to { Holds.requireHoldable(0) },
    "hook-shared-org" to { DeliveryTime(20, 10) },
    "hook-third-party" to { ExternalLibraryGuards.throwIllegalArgument("hook-secret") },
    "hook-api-check" to { it.failWithCheck() },
)

/** Builds an aggregate model in `com.example.catalog.domain.sku` deciding `com.example.catalog.api.sku.CreateSku`. */
fun skuModel(): AggregateModel<SkuState> = aggregate<SkuState>("catalog", "sku") {
    initial { SkuState(it.id) }
    decide<CreateSku>(Creation.ALLOWED) { _, body ->
        if (body.case == "ok") {
            return@decide Decision.events(SkuCreated(command.ref.id))
        }
        decideActions[body.case]?.invoke(body)
        Decision.NoOp
    }
    decide<DeleteAggregate> { _, _ ->
        Holds.requireHoldable(0)
        Decision.NoOp
    }
    after(include = setOf(CreateSku::class.java)) { _, body ->
        val skuCommand = body as CreateSku
        hookActions[skuCommand.case]?.invoke(skuCommand)
        emptyList()
    }
    evolve<SkuCreated> { }
}
