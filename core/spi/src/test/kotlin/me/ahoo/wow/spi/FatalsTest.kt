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

package me.ahoo.wow.spi

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

/** One definition of a fatal failure: a VirtualMachineError but a StackOverflowError, nothing else. */
class FatalsTest {
    @Test
    fun `a virtual machine error is fatal`() {
        Fatals.isFatal(OutOfMemoryError()).assert().isTrue()
        Fatals.isFatal(InternalError()).assert().isTrue()
    }

    @Test
    fun `a stack overflow is not fatal`() {
        Fatals.isFatal(StackOverflowError()).assert().isFalse()
    }

    @Test
    fun `another error is not fatal`() {
        Fatals.isFatal(LinkageError()).assert().isFalse()
        Fatals.isFatal(NoClassDefFoundError()).assert().isFalse()
        Fatals.isFatal(NotImplementedError()).assert().isFalse()
    }

    @Test
    fun `an exception is not fatal`() {
        Fatals.isFatal(IllegalStateException()).assert().isFalse()
    }
}
