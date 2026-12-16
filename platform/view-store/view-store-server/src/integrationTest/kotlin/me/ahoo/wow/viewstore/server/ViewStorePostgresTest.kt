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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.wire.DevelopmentHeaders
import me.ahoo.wow.api.wire.WowHeaders
import me.ahoo.wow.tck.containers.WowContainers
import me.ahoo.wow.viewstore.api.ViewStoreContext
import me.ahoo.wow.viewstore.domain.view.ViewConfigs
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders

/**
 * The view store's contract on PostgreSQL (decision D196): the views' log and snapshots in a container,
 * and their snapshot queries served there.
 */
class ViewStorePostgresTest : ViewStoreContract() {
    private val postgres = WowContainers.postgres

    override val store: ViewStoreNode = startViewStore(
        "spring.datasource.url" to postgres.jdbcUrl,
        "spring.datasource.username" to postgres.username,
        "spring.datasource.password" to postgres.password,
        "wow.log.partitions" to 4,
        *SYSTEM_VIEWS,
        profiles = listOf("postgres", "dev"),
    )

    @Test
    fun `capabilities endpoint reflects caller roles and enforces access guards on PostgreSQL`() {
        val anonymous = store.get(CAPABILITIES, Who.ANONYMOUS).assertOk()
        anonymous.header(HttpHeaders.CACHE_CONTROL).assert().contains("private").contains("no-cache")
        anonymous.json["available"].asBoolean().assert().isTrue()
        anonymous.json["audiences"]["personal"]["create"].asBoolean().assert().isFalse()
        anonymous.json["audiences"]["shared"]["create"].asBoolean().assert().isFalse()
        anonymous.json["audiences"]["system"]["edit"].asBoolean().assert().isFalse()
        anonymous.json["changeAudience"].asBoolean().assert().isFalse()
        anonymous.json["preferences"]["reorder"].asBoolean().assert().isFalse()
        anonymous.json["datasetWording"]["edit"].asBoolean().assert().isFalse()
        anonymous.json["limits"]["maxViewConfigBytes"].asInt().assert().isEqualTo(ViewConfigs.MAX_CONFIG_BYTES)

        val member = store.get(CAPABILITIES, Who.user("alice")).assertOk().json
        member["audiences"]["personal"]["create"].asBoolean().assert().isTrue()
        member["audiences"]["shared"]["create"].asBoolean().assert().isFalse()
        member["preferences"]["setDefault"].asBoolean().assert().isTrue()

        val sharedEditor = store.get(
            CAPABILITIES,
            Who.user("carol", null, ViewStoreRoles.SHARED_WRITER),
        ).assertOk().json
        sharedEditor["audiences"]["shared"]["save"].asBoolean().assert().isTrue()
        sharedEditor["changeAudience"].asBoolean().assert().isTrue()
        sharedEditor["datasetWording"]["edit"].asBoolean().assert().isTrue()

        val platformAdmin = store.get(
            CAPABILITIES,
            Who.user(
                "admin",
                ViewStoreContext.SYSTEM_TENANT_ID,
                ViewStoreRoles.SHARED_WRITER,
                ViewStoreRoles.SYSTEM_WRITER,
            ),
        ).assertOk().json
        platformAdmin["audiences"]["system"]["edit"].asBoolean().assert().isTrue()

        val ownerless = Who(mapOf(DevelopmentHeaders.USER to "viewer", DevelopmentHeaders.APP to Who.APP))
        store.get(CAPABILITIES, ownerless)
            .assertOk().json["audiences"]["personal"]["create"].asBoolean().assert().isFalse()
        store.get(CAPABILITIES, Who.user("alice", null, ViewStoreRoles.SHARED_WRITER).withoutApp)
            .assertOk().json["audiences"]["shared"]["create"].asBoolean().assert().isFalse()

        store.get(CAPABILITIES, Who.user("mallory", "t1", ViewStoreRoles.SYSTEM_WRITER))
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        store.get(CAPABILITIES, Who.user("system:internal"))
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
        store.get(CAPABILITIES, Who.user("alice").with(WowHeaders.SPACE, "other-space"))
            .assertProblem(FORBIDDEN, "wow.auth.forbidden")
    }

    private companion object {
        const val CAPABILITIES = "/view-store/capabilities"
        const val FORBIDDEN = 403
    }
}
