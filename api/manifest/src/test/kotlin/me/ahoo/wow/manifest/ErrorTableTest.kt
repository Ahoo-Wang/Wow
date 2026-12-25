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

package me.ahoo.wow.manifest

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FrameworkCodes
import org.junit.jupiter.api.Test

/** Unified error code, HTTP status and RFC 9457 title resolution ([ErrorTable]). */
class ErrorTableTest {
    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "shop",
                errors = listOf(
                    ErrorManifest("shop.cart.full", 409, "The cart is full."),
                    ErrorManifest("shared.agreed", 409, "Agreed title"),
                    ErrorManifest("shared.split", 409, "Shop title"),
                ),
            ),
            ContextManifest(
                name = "billing",
                errors = listOf(
                    ErrorManifest("shared.agreed", 409, "Agreed title"),
                    ErrorManifest("shared.split", 409, "Billing title"),
                ),
            ),
        ),
    )

    @Test
    fun `status should resolve overrides, ifMatch 412, context table, framework table and fallbacks in order`() {
        val table = ErrorTable(
            manifest,
            overrides = mapOf(
                "shop.cart.full" to 400,
                FrameworkCodes.AGGREGATE_NOT_FOUND to 410,
            ),
        )
        table.configured("shop.cart.full").assert().isEqualTo(400)
        table.configured("shop.unknown").assert().isNull()

        // Host override wins over context and framework tables.
        table.status("shop.cart.full", "shop").assert().isEqualTo(400)
        table.status(ErrorManifest("shop.cart.full", 409)).assert().isEqualTo(400)
        table.status(FrameworkCodes.AGGREGATE_NOT_FOUND).assert().isEqualTo(410)

        // If-Match turns version-mismatch into 412 unless overridden.
        table.status(FrameworkCodes.AGGREGATE_VERSION_MISMATCH, ifMatch = false).assert().isEqualTo(409)
        table.status(FrameworkCodes.AGGREGATE_VERSION_MISMATCH, ifMatch = true).assert().isEqualTo(412)
        ErrorTable(manifest, overrides = mapOf(FrameworkCodes.AGGREGATE_VERSION_MISMATCH to 409))
            .status(FrameworkCodes.AGGREGATE_VERSION_MISMATCH, ifMatch = true).assert().isEqualTo(409)

        // Context table, framework table, and unknown-code defaults.
        table.status("shared.agreed", "shop").assert().isEqualTo(409)
        table.status(FrameworkCodes.QUERY_INVALID).assert().isEqualTo(400)
        table.status("shop.unlisted", "shop").assert().isEqualTo(FrameworkErrors.DOMAIN_REJECTION_STATUS)
        table.status("wow.future.unknown").assert().isEqualTo(FrameworkErrors.INTERNAL_ERROR_STATUS)
    }

    @Test
    fun `find, framework and contextErrors should preserve lookup precedence and declaration order`() {
        val table = ErrorTable(manifest)
        table.find("shop.cart.full", "shop")?.status.assert().isEqualTo(409)
        table.find("shop.cart.full", "billing").assert().isNull()
        table.find(FrameworkCodes.AUTH_FORBIDDEN, "shop")?.status.assert().isEqualTo(403)
        table.framework(FrameworkCodes.AUTH_FORBIDDEN)?.status.assert().isEqualTo(403)
        table.framework("shop.cart.full").assert().isNull()
        table.contextErrors("shop").map { it.code }.assert()
            .containsExactly("shop.cart.full", "shared.agreed", "shared.split")
        table.contextErrors("missing").assert().isEmpty()
        table.contextErrors(null).assert().isEmpty()
    }

    @Test
    fun `title should resolve framework titles, context descriptions and unique cross-context descriptions`() {
        val table = ErrorTable(manifest)
        table.title(FrameworkCodes.CALL_COMMAND_FORBIDDEN, "shop").assert().isEqualTo("Call forbidden")
        table.title("shop.cart.full", "shop").assert().isEqualTo("The cart is full.")
        table.title("shop.cart.full", null).assert().isEqualTo("The cart is full.")
        table.title("shared.agreed", null).assert().isEqualTo("Agreed title")
        table.title("shared.split", "shop").assert().isEqualTo("Shop title")
        table.title("shared.split", "billing").assert().isEqualTo("Billing title")
        table.title("shared.split", null).assert().isNull()
        table.title("shop.unlisted", "shop").assert().isNull()
    }
}
