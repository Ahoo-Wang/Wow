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

package me.ahoo.wow.query.index

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import org.junit.jupiter.api.Test

class QueryIndexesTest {
    @Test
    fun `each access attribute the Manifest declares has an index of its own path`() {
        val access = listOf(
            AccessAttributeManifest("department", AccessAttributeManifest.Type.STRING),
            AccessAttributeManifest("sharedWith", AccessAttributeManifest.Type.STRING, multiple = true),
        )
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest("order", state = StateManifest("#/\$defs/Order"), access = access),
                        AggregateManifest("cart", state = StateManifest("#/\$defs/Order")),
                    ),
                ),
            ),
        )
        QueryIndexDeclaration.accessOf(manifest, "shop", "order").assert().containsExactly(
            QueryIndexDeclaration("access_department", listOf("access.department")),
            QueryIndexDeclaration("access_sharedWith", listOf("access.sharedWith")),
        )
        QueryIndexDeclaration.accessOf(manifest, "shop", "cart").assert().isEmpty()
        QueryIndexDeclaration.accessOf(manifest, "other", "order").assert().isEmpty()
    }

    @Test
    fun `declarations are read from the state schema of the Manifest`() {
        fun manifest(state: Map<String, Any?>) = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(AggregateManifest("order", state = StateManifest("#/\$defs/Order")))
                )
            ),
            defs = mapOf("Order" to state),
        )
        val declared = manifest(
            mapOf(
                QueryIndexDeclaration.KEYWORD to listOf(
                    mapOf("name" to "ix_order_state_name", "keys" to listOf("state.name", "ownerId")),
                ),
            ),
        )
        QueryIndexDeclaration.of(declared, "shop", "order").assert()
            .containsExactly(QueryIndexDeclaration("ix_order_state_name", listOf("state.name", "ownerId")))
        QueryIndexDeclaration.of(declared, "shop", "cart").assert().isEmpty()
        QueryIndexDeclaration.of(declared, "other", "order").assert().isEmpty()
        QueryIndexDeclaration.of(manifest(emptyMap()), "shop", "order").assert().isEmpty()
        QueryIndexDeclaration.of(Manifest(contexts = declared.contexts), "shop", "order").assert().isEmpty()
        listOf<Any>(
            "ix",
            listOf("ix"),
            listOf(mapOf("name" to "ix")),
            listOf(mapOf("name" to "ix", "keys" to listOf(1))),
            listOf(mapOf("name" to 1, "keys" to listOf("state.name"))),
        ).forEach { malformed ->
            assertThrownBy<IllegalArgumentException> {
                QueryIndexDeclaration.of(manifest(mapOf(QueryIndexDeclaration.KEYWORD to malformed)), "shop", "order")
            }
        }
    }

    @Test
    fun `a declaration is named and has a key`() {
        assertThrownBy<IllegalArgumentException> { QueryIndexDeclaration("", listOf("state.name")) }
        assertThrownBy<IllegalArgumentException> { QueryIndexDeclaration("ix", emptyList()) }
        listOf(
            "bad\"name",
            "bad; DROP TABLE x",
            "bad-name",
            "bad name",
            "bad.name",
            "索引",
        ).forEach { invalid ->
            assertThrownBy<IllegalArgumentException> { QueryIndexDeclaration(invalid, listOf("state.name")) }
        }
    }

    @Test
    fun `optional descending keys are read from the Manifest and validated against the keys after the leading one (#8864)`() {
        fun manifest(state: Map<String, Any?>) = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(AggregateManifest("order", state = StateManifest("#/\$defs/Order"))),
                ),
            ),
            defs = mapOf("Order" to state),
        )
        val declared = manifest(
            mapOf(
                QueryIndexDeclaration.KEYWORD to listOf(
                    mapOf(
                        "name" to "ix_order_status_created_desc",
                        "keys" to listOf("state.status", "state.createdAt", "ownerId"),
                        "descending" to listOf("state.createdAt"),
                    ),
                ),
            ),
        )
        val parsed = QueryIndexDeclaration.of(declared, "shop", "order").single()
        parsed.assert().isEqualTo(
            QueryIndexDeclaration(
                "ix_order_status_created_desc",
                listOf("state.status", "state.createdAt", "ownerId"),
                setOf("state.createdAt"),
            ),
        )
        parsed.descending.assert().containsExactly("state.createdAt")
        parsed.toString().assert().contains("descending=[state.createdAt]")
        val ascending = QueryIndexDeclaration(
            "ix_order_status_created_desc",
            listOf("state.status", "state.createdAt", "ownerId")
        )
        parsed.assert().isNotEqualTo(ascending)
        ascending.toString().assert().doesNotContain("descending")

        // Malformed descending entries are refused.
        listOf<Any>(
            listOf(mapOf("name" to "ix", "keys" to listOf("state.a", "state.b"), "descending" to "state.b")),
            listOf(mapOf("name" to "ix", "keys" to listOf("state.a", "state.b"), "descending" to listOf(1))),
            listOf(
                mapOf(
                    "name" to "ix",
                    "keys" to listOf("state.a", "state.b"),
                    "descending" to listOf("state.b", "state.b")
                ),
            ),
            listOf(mapOf("name" to "ix", "keys" to listOf("state.a", "state.b"), "descending" to listOf("state.a"))),
            listOf(mapOf("name" to "ix", "keys" to listOf("state.a", "state.b"), "descending" to listOf("state.c"))),
        ).forEach { malformed ->
            assertThrownBy<IllegalArgumentException> {
                QueryIndexDeclaration.of(manifest(mapOf(QueryIndexDeclaration.KEYWORD to malformed)), "shop", "order")
            }
        }
        assertThrownBy<IllegalArgumentException> {
            QueryIndexDeclaration("ix", listOf("state.a"), setOf("state.a"))
        }.hasMessageContaining("leading key")
        assertThrownBy<IllegalArgumentException> {
            QueryIndexDeclaration("ix", listOf("state.a", "state.b"), setOf("state.c"))
        }.hasMessageContaining("not among its keys after the leading one")
    }
}
