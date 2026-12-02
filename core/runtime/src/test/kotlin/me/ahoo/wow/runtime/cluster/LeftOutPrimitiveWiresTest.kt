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

package me.ahoo.wow.runtime.cluster

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.api.result.Violation
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DatabindException
import tools.jackson.databind.cfg.PackageVersion

/**
 * A command whose Java record takes a primitive, read from a wire that leaves it out (#7760): a forward from another
 * node or the command topic ([ClusterCodec.command]) refuses it as a port does, `wow.command.malformed` naming the
 * property, on every Jackson minor; a timer's command, stored by its own context ([ClusterCodec.storedCommand]), is read
 * as the context reads its stored events.
 */
class LeftOutPrimitiveWiresTest {
    data class Restocked(val sku: String)

    class Stock

    private val model = aggregate<Stock>("shop", "stock") {
        initial { Stock() }
        decide<JavaRestock>(Creation.ALLOWED) { _, body -> Decision.events(Restocked(body.sku())) }
        evolve<Restocked> { }
    }

    private fun wire(json: String): CommandWire = ClusterCodec.wire(
        model,
        Command("c-1", "r-1", model.type.ref("t", "s-1"), JavaRestock("s", 1)),
    ).copyWith(body = ClusterCodec.mapper.readTree(json))

    @Test
    fun `a forwarded or topic-routed command that leaves out a primitive its record takes is malformed`() {
        val read = ClusterCodec.command(model, wire("""{"sku":"s"}""")) as WireCommand.Malformed

        read.error.code.assert().isEqualTo(FrameworkCodes.COMMAND_MALFORMED)
        read.error.violations.assert()
            .containsExactly(Violation.of("quantity", "wrong-kind", "A value is required, given none."))
    }

    @Test
    fun `a timer's stored command that leaves out a primitive is refused on Boot's Jackson and read as 0 on 3_2`() {
        val stored = wire("""{"sku":"s"}""")
        when (PackageVersion.VERSION.minorVersion) {
            1 -> assertThrows<DatabindException> { ClusterCodec.storedCommand(model, stored) }
            else -> ClusterCodec.storedCommand(model, stored)!!.body.assert().isEqualTo(JavaRestock("s", 0))
        }
    }
}
