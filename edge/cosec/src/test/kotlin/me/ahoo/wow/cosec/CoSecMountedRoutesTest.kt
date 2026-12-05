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

package me.ahoo.wow.cosec

import me.ahoo.test.asserts.assert
import me.ahoo.wow.runtime.admission.CommandAuthorizer
import me.ahoo.wow.runtime.admission.CommandGateway
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * A mounted command's public routes behind CoSec's pipeline in enforce mode (#7527, D513): CoSec decides them as the
 * command's action, `<context>:<command>`, on the aggregate type or on the aggregate of the path's id, as it decides
 * every command route, never as `http:POST` on their path. The authorizer names the command as it arrives by the same
 * action, so one policy guards both.
 */
class CoSecMountedRoutesTest {
    /** A node with [ImportCart] mounted under the cart, behind a pipeline whose platform document holds [statements]. */
    private class Mounted(statements: String, authorized: Boolean = false) {
        val cosec = CoSecPipeline(manifest = cartManifest(mounted = true), platform = platform(statements))
        val node = CoSecNode(
            callers = CoSecCallerResolver(CoSecCallerOptions()),
            cosec = cosec,
            authorizer = if (authorized) CoSecCommandAuthorizer(cosec.checker) else CommandAuthorizer.ALLOW_ALL,
            mounted = true,
        )

        /** Imports into the cart [id] when it is not null, else into one the server chooses, as `alice` of `acme`. */
        fun import(id: String?): Int {
            cosec.asked.clear()
            val path = if (id == null) "/shop/cart/import-cart" else "/shop/cart/$id/import-cart"
            return node.post(path, """{"legacyNote":"from v9"}""", mapOf("Authorization" to "Bearer alice;acme")).first
        }

        /** What the pipeline decided the last request as. */
        fun decidedAs(): String = cosec.asked.first().toString()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "c-1"])
    fun `a policy on the mounted command's action permits its routes, and the command it becomes runs`(id: String) {
        val mounted = Mounted(BY_NAME)
        mounted.import(id.ifEmpty { null }).assert().isEqualTo(200)
        mounted.decidedAs().assert().isEqualTo(if (id.isEmpty()) "shop:ImportCart cart" else "shop:ImportCart cart/c-1")
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "c-1"])
    fun `a broad http POST policy does not cover a mounted command's routes`(id: String) {
        val mounted = Mounted(HTTP_POST)
        mounted.import(id.ifEmpty { null }).assert().isEqualTo(403)
        mounted.decidedAs().assert().isEqualTo(if (id.isEmpty()) "shop:ImportCart cart" else "shop:ImportCart cart/c-1")
    }

    @Test
    fun `a policy on the command's action and a broad http POST one together permit it`() {
        Mounted("$BY_NAME, $HTTP_POST").import(null).assert().isEqualTo(200)
    }

    @Test
    fun `a document with neither refuses it`() {
        val mounted = Mounted(ADD_ITEM)
        mounted.import(null).assert().isEqualTo(403)
        mounted.decidedAs().assert().isEqualTo("shop:ImportCart cart")
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "c-1"])
    fun `a policy on every action of the context permits it`(id: String) {
        val shop = """{ "name": "the shop", "effect": "allow", "action": "shop:*" }"""
        Mounted(shop).import(id.ifEmpty { null }).assert().isEqualTo(200)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "c-1"])
    fun `a deny on http POST does not reach it`(id: String) {
        val deny = """{ "name": "no posts", "effect": "deny", "action": "http:POST" }"""
        Mounted("$ALL, $deny").import(id.ifEmpty { null }).assert().isEqualTo(200)
    }

    @Test
    fun `the authorizer names a mounted command as it arrives by its command action`() {
        val mounted = Mounted(ALL, authorized = true)
        mounted.import(null).assert().isEqualTo(200)
        // The pipeline's decision first, then the authorizer's: the command as it arrives, then the one it became.
        mounted.cosec.asked[1].toString().assert().isEqualTo("shop:ImportCart cart/${CommandGateway.UNADDRESSED}")
        mounted.cosec.asked.drop(2).single().action.assert().isEqualTo("shop:OpenCart")
    }

    @Test
    fun `with the authorizer on, a policy on the command by id alone no longer covers the route without an id`() {
        // An http:POST allow let the pipeline through on main, and the authorizer decided the command on cart/(none),
        // which cart/* matches. The route without an id is now decided on cart, which cart/* does not match.
        val byId = """{ "name": "imports", "effect": "allow", "action": "shop:ImportCart", "resource": "cart/*" }"""
        val opened = """{ "name": "opened", "effect": "allow", "action": "shop:OpenCart", "resource": "cart/*" }"""
        val statements = "$HTTP_POST, $byId, $opened"
        Mounted(statements, authorized = true).import(null).assert().isEqualTo(403)
        Mounted(statements, authorized = true).import("c-1").assert().isEqualTo(200)
    }

    @ParameterizedTest
    @ValueSource(strings = ["AddItem", "ImportCart"])
    fun `an internal command's route is still decided as an unknown path`(command: String) {
        val cosec = CoSecPipeline(manifest = cartManifest(mounted = true, internal = setOf(command)))
        val node = CoSecNode(
            callers = CoSecCallerResolver(CoSecCallerOptions()),
            cosec = cosec,
            mounted = true,
            internal = setOf(command),
        )
        val path = if (command == "AddItem") "/shop/cart/c-1/add-item" else "/shop/cart/c-1/import-cart"
        val (status, problem) = node.post(path, """{"sku":"s"}""", mapOf("Authorization" to "Bearer alice;acme"))
        cosec.asked.single().action.assert().isEqualTo("http:POST")
        status.assert().isEqualTo(404)
        problem!!["detail"].asString().assert().isEqualTo("No route POST $path.")
    }

    private companion object {
        const val ALL = """{ "name": "all", "effect": "allow", "action": "*" }"""
        const val BY_NAME =
            """{ "name": "imports", "effect": "allow", "action": "shop:ImportCart", "resource": ["cart", "cart/*"] }"""
        const val HTTP_POST = """{ "name": "posts", "effect": "allow", "action": "http:POST" }"""
        const val ADD_ITEM =
            """{ "name": "items added", "effect": "allow", "action": "shop:AddItem", "resource": "cart/*" }"""

        /** A platform document of one policy of [statements], bound to everyone in every app and space. */
        fun platform(statements: String) = """
            {
              "schema": 2,
              "revision": 1,
              "publishedAt": "2026-12-05T00:00:00Z",
              "policies": [{ "id": "shop", "statements": [$statements] }],
              "bindings": [{ "id": "shop", "subject": "*", "app": "*", "space": "*", "policy": "shop" }]
            }
        """
    }
}
