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

package me.ahoo.wow.query.tck

import me.ahoo.test.asserts.assert
import me.ahoo.wow.query.tck.DatasetAccessSpec.AccessRecord
import org.junit.jupiter.api.Test

/** A TCK's access record in a failure's text names its attributes, never their values (#8117). */
class AccessRecordTextTest {
    @Test
    fun `an access record names its attributes, never their values`() {
        AccessRecord("t", "d-1", 2, mapOf("owner" to "alice", "region" to "north-7")).toString().assert()
            .isEqualTo("AccessRecord(t/d-1@2, [owner, region])")
        AccessRecord("t", "d-1", 2, null).toString().assert().isEqualTo("AccessRecord(t/d-1@2, null)")
    }
}
