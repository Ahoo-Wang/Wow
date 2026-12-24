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

package me.ahoo.wow.postgres

import me.ahoo.test.asserts.assert
import me.ahoo.wow.spi.log.AppendOutcome

/** Why the stream answered so was surely not written, a [T]: the cause of its [AppendOutcome.Unwritable]. */
internal inline fun <reified T : Throwable> AppendOutcome.unwritten(): T {
    assert().isInstanceOf(AppendOutcome.Unwritable::class.java)
    val cause = (this as AppendOutcome.Unwritable).cause
    cause.assert().isInstanceOf(T::class.java)
    return cause as T
}
