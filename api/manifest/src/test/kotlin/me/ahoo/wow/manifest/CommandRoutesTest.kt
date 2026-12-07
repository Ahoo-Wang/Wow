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
import me.ahoo.wow.api.aggregate.Creation
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class CommandRoutesTest {
    @ParameterizedTest
    @CsvSource(
        "AddCartItem, add-cart-item",
        "PutItem, put-item",
        "Checkout, checkout",
        "checkout, checkout",
        "HTTPRequest, http-request",
        "OrderID, order-id",
        "AddItemV2, add-item-v2",
        "Cart2Item, cart2-item",
        "add_item, add-item",
        "'Add Item', add-item",
        "already-kebab, already-kebab",
        "A, a",
        "wow.lifecycle.RestoreAggregate, wow.lifecycle.restore-aggregate",
    )
    fun `a command name should become its kebab-case segment`(name: String, segment: String) {
        CommandRoutes.segment(name).assert().isEqualTo(segment)
    }

    @Test
    fun `every command should have a route by id`() {
        CommandRoutes.of("shop", "cart", "AddCartItem", Creation.NONE).assert().containsExactly(
            RouteManifest("POST", "/shop/cart/{id}/add-cart-item"),
        )
    }

    @Test
    fun `a creation command should also have a route without an id`() {
        listOf(Creation.REQUIRED, Creation.ALLOWED).forEach { creation ->
            CommandRoutes.of("shop", "cart_item", "CreateCart", creation).assert().containsExactly(
                RouteManifest("POST", "/shop/cart_item/{id}/create-cart"),
                RouteManifest("POST", "/shop/cart_item/create-cart"),
            )
        }
    }

    @Test
    fun `a mounted command should also have a route without an id`() {
        val routes = CommandRoutes.of("shop", "customer", "ImportCustomer", Creation.NONE, unaddressed = true)
        routes.assert().containsExactly(
            RouteManifest("POST", "/shop/customer/{id}/import-customer"),
            RouteManifest("POST", "/shop/customer/import-customer"),
        )
        CommandRoutes.unaddressed("shop", "customer", "ChangePassword")
            .assert().isEqualTo(RouteManifest("POST", "/shop/customer/change-password"))
    }

    @Test
    fun `every command of an aggregate whose id is its owner's should also have a route without an id`() {
        listOf(Creation.NONE, Creation.REQUIRED, Creation.ALLOWED).forEach { creation ->
            CommandRoutes.of("shop", "basket", "PutItem", creation, unaddressed = true).assert().containsExactly(
                RouteManifest("POST", "/shop/basket/{id}/put-item"),
                RouteManifest("POST", "/shop/basket/put-item"),
            )
        }
    }

    @Test
    fun `the delete of the caller's own aggregate should name no id`() {
        CommandRoutes.ownDeleteRoute("shop", "basket").assert().isEqualTo(RouteManifest("DELETE", "/shop/basket"))
        CommandRoutes.deleteRoute("shop", "basket").assert().isEqualTo(RouteManifest("DELETE", "/shop/basket/{id}"))
    }

    @Test
    fun `an owned lifecycle command should have its route by id and the caller's own`() {
        SystemCommands.lifecycle("shop", "basket", "wow.lifecycle.TransferSpace", owned = true).routes.assert()
            .containsExactly(
                RouteManifest("POST", "/shop/basket/{id}/wow.lifecycle.transfer-space"),
                RouteManifest("POST", "/shop/basket/wow.lifecycle.transfer-space"),
            )
        val delete = SystemCommands.lifecycle("shop", "basket", SystemCommands.DELETE_AGGREGATE, owned = true)
        delete.system.assert().isTrue()
        delete.schema.assert().isEqualTo(Manifest.schemaRef(SystemCommands.DELETE_AGGREGATE))
        delete.routes.assert().containsExactly(
            RouteManifest("DELETE", "/shop/basket/{id}"),
            RouteManifest("DELETE", "/shop/basket"),
        )
        // Not owned, a lifecycle command keeps its route by id alone.
        SystemCommands.lifecycle("shop", "basket", SystemCommands.DELETE_AGGREGATE).routes.assert()
            .containsExactly(RouteManifest("DELETE", "/shop/basket/{id}"))
        SystemCommands.lifecycle("shop", "basket", "wow.lifecycle.TransferSpace").routes.assert()
            .containsExactly(RouteManifest("POST", "/shop/basket/{id}/wow.lifecycle.transfer-space"))
    }

    @Test
    fun `the framework's segments should be reserved`() {
        CommandRoutes.isReserved("query").assert().isTrue()
        CommandRoutes.isReserved("state").assert().isTrue()
        CommandRoutes.isReserved("trace").assert().isTrue()
        CommandRoutes.isReserved("wow.lifecycle.restore-aggregate").assert().isTrue()
        CommandRoutes.isReserved("wow.anything").assert().isTrue()
        CommandRoutes.isReserved("query-orders").assert().isFalse()
        CommandRoutes.isReserved("trace-order").assert().isFalse()
        CommandRoutes.isReserved("wow").assert().isFalse()
        CommandRoutes.RESERVED_CONTEXT.assert().isEqualTo("wow")
    }

    @Test
    fun `idVariable, routeOf and pathOf should recognise any id variable name (#7931)`() {
        CommandRoutes.idVariable("/shop/cart/{id}/open-cart").assert().isEqualTo("id")
        CommandRoutes.idVariable("/shop/cart/{cartId}/open-cart").assert().isEqualTo("cartId")
        CommandRoutes.idVariable("/shop/cart/{id}/items/{itemId}").assert().isEqualTo("id")
        CommandRoutes.idVariable("/shop/cart/open-cart").assert().isNull()

        val byId = RouteManifest("POST", "/shop/cart/{cartId}/open-cart")
        val unaddressed = RouteManifest("POST", "/shop/cart/open-cart")
        val routes = listOf(byId, unaddressed)
        CommandRoutes.routeOf(routes, byId = true).assert().isEqualTo(byId)
        CommandRoutes.routeOf(routes, byId = false).assert().isEqualTo(unaddressed)

        CommandRoutes.pathOf(byId, "c-1").assert().isEqualTo("/shop/cart/c-1/open-cart")
        CommandRoutes.pathOf(byId, null).assert().isEqualTo("/shop/cart/{cartId}/open-cart")
        CommandRoutes.pathOf(unaddressed, "c-1").assert().isEqualTo("/shop/cart/open-cart")
    }
}
