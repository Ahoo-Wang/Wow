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

package me.ahoo.wow.analytics.catalog.client

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import java.net.URI

/** Regression tests for #9298: redacting credentials, queries, and fragments in [ShownEndpoint]. */
class ShownEndpointTest {
    @Test
    fun `stripUserInfo and shownEndpoint redact credentials, query, and fragment across URI forms`() {
        val withCredsAndQuery = URI.create("http://ops-user:top-secret@ops-service:9098/prefix/?token=q-secret#frag")
        ShownEndpoint.stripUserInfo(withCredsAndQuery)
            .assert().isEqualTo(URI.create("http://ops-service:9098/prefix/?token=q-secret#frag"))
        ShownEndpoint.shownEndpoint(withCredsAndQuery)
            .assert().isEqualTo("http://ops-service:9098/prefix/")

        // Registry-style authority (host containing an underscore leaves rawUserInfo null).
        val registryStyle = URI.create("http://ops-user:top-secret@ops_svc:9098?token=q-secret#frag")
        ShownEndpoint.stripUserInfo(registryStyle)
            .assert().isEqualTo(URI.create("http://ops_svc:9098?token=q-secret#frag"))
        ShownEndpoint.shownEndpoint(registryStyle)
            .assert().isEqualTo("http://ops_svc:9098")

        // IPv6 host with user info and query.
        val ipv6 = URI.create("http://ops-user:top-secret@[::1]:9098/?token=q-secret")
        ShownEndpoint.stripUserInfo(ipv6)
            .assert().isEqualTo(URI.create("http://[::1]:9098/?token=q-secret"))
        ShownEndpoint.shownEndpoint(ipv6)
            .assert().isEqualTo("http://[::1]:9098/")

        // An '@' in the path is preserved when authority has no userinfo.
        ShownEndpoint.stripUserInfo(URI.create("http://127.0.0.1:9098/@ops/v1"))
            .assert().isEqualTo(URI.create("http://127.0.0.1:9098/@ops/v1"))

        // Authority-less (opaque) and scheme-less URIs are handled safely without leaking query/fragment/userinfo.
        ShownEndpoint.stripUserInfo(URI.create("urn:ops:service"))
            .assert().isEqualTo(URI.create("urn:ops:service"))
        ShownEndpoint.shownEndpoint(URI.create("urn:ops:service?token=q-secret#frag"))
            .assert().isEqualTo("urn:ops:service")
        ShownEndpoint.stripUserInfo(URI.create("//ops-user:top-secret@ops-service:9098/prefix"))
            .assert().isEqualTo(URI.create("//ops-service:9098/prefix"))
        ShownEndpoint.shownEndpoint(URI.create("//ops-user:top-secret@ops-service:9098/prefix?k=v#f"))
            .assert().isEqualTo("//ops-service:9098/prefix")
    }
}
