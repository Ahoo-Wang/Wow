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

package me.ahoo.wow.spi.config

import me.ahoo.test.asserts.assert
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** What a refusal shows of a configured address (#7640). */
class ShownAddressTest {
    @ParameterizedTest
    @ValueSource(strings = ["node:9191", "my_host:9191", "[::1]:9191", "[fe80::1%eth0]:9191", "a:9092, b-2.c:9092"])
    fun `a host, a port, an IP literal or a list of them should be shown whole`(address: String) {
        shownAddress(address).assert().isEqualTo(address)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "user:pw@node:9191", "node:9191/path", "node:9191/?token=x", "node:9191#f", "node:9191;password=x",
            "node:9191&token=x", "node=x", "http://node:9191", "node:9191\\x", "node\t:9191",
        ],
    )
    fun `user info, a path, a query or any other mark should hide it`(address: String) {
        shownAddress(address).assert().isNull()
    }
}
