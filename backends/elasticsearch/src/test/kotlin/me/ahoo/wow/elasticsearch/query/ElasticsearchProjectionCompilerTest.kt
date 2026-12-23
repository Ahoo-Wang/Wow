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

package me.ahoo.wow.elasticsearch.query

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.QueryField
import org.junit.jupiter.api.Test

class ElasticsearchProjectionCompilerTest {
    private val schema = nativeSchema(
        fields = mapOf(
            QueryField("tenantId") to nativeBindings(QueryField("tenant_id")),
            QueryField("access.region") to nativeBindings(QueryField("access.region")),
            QueryField("access.team") to nativeBindings(QueryField("access.team")),
            QueryField("state") to nativeBindings(QueryField(PAYLOAD)),
            QueryField("state.name") to nativeBindings(QueryField("$PAYLOAD.name")),
        ),
    )

    @Test
    fun `should fetch the whole source for a projection that keeps any of the payload`() {
        listOf(
            Projection(),
            including("state"),
            including("tenantId", "state.name"),
            excluding("tenantId"),
            excluding("tenantId", "state.name"),
        ).forEach { projection ->
            compile(projection).assert().describedAs("$projection").isNull()
        }
    }

    @Test
    fun `should leave the payload on the server for a projection without it`() {
        checkNotNull(compile(including("tenantId", "access.region", "access.team"))).let { filter ->
            filter.includes().assert().containsExactly("tenant_id", "access")
            filter.excludes().assert().isEmpty()
        }
        checkNotNull(compile(excluding("tenantId", "state"))).let { filter ->
            filter.includes().assert().isEmpty()
            filter.excludes().assert().containsExactly(PAYLOAD)
        }
    }

    private fun compile(projection: Projection) =
        ElasticsearchProjectionCompiler.compile(projection, PAYLOAD, schema)

    private fun including(vararg paths: String) = Projection(include = paths.map { QueryField(it) })

    private fun excluding(vararg paths: String) = Projection(exclude = paths.map { QueryField(it) })

    private companion object {
        const val PAYLOAD = "document"
    }
}
