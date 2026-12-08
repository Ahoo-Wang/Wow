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

package me.ahoo.wow.kernel

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.lifecycle.DeleteAggregate
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows

/**
 * A model is built only when the kernel can look up every key it declares a function for (#8432): the kernel finds a
 * decide function by its command body's class and an evolve function by its event's, and runs an after hook by the
 * command's class, so a key no body is of exactly (an interface or an abstract class, sealed or not, `Any`, the admitted
 * `Command`) would handle nothing. A model written as code has no compiler to refuse it, so the model refuses it when it
 * is built.
 */
class HandlerKeysTest {
    class Cart(val id: String)

    sealed interface CartCommand

    data class AddItem(val sku: String) : CartCommand

    data class RemoveItem(val sku: String) : CartCommand

    sealed class SealedCommand

    data class Clear(val reason: String) : SealedCommand()

    abstract class AbstractCommand

    interface PlainCommand

    data class ItemAdded(val sku: String) : CartEvent

    sealed interface CartEvent

    abstract class AbstractEvent

    sealed interface SealedMount

    /** A case of the table: the model it builds, and the message of its refusal, or null when it is built. */
    private class Row(val name: String, val refusal: String?, val block: AggregateModelBuilder<Cart>.() -> Unit)

    private fun decides(type: Class<*>, kind: String) =
        "shop.cart declares a decide function for ${type.name}, $kind: the kernel finds a decide function by its " +
            "command's class, which is never $kind, so nothing would be handled under it. Declare one for each " +
            "command class."

    private fun evolves(type: Class<*>, kind: String) =
        "shop.cart declares an evolve function for ${type.name}, $kind: the kernel finds an evolve function by its " +
            "event's class, which is never $kind, so nothing would be handled under it. Declare one for each event " +
            "class."

    private fun afterNames(vararg types: Class<*>) =
        "shop.cart has an after hook that names ${types.map { it.name }} in its include or exclude, which are none " +
            "of the commands it decides: a hook runs after a command by the command's class, so name the command " +
            "classes it decides, or a lifecycle or schedule command."

    private val interfaceKind = "an interface"
    private val abstractKind = "an abstract class"

    private val rows = listOf(
        Row("decide of a sealed interface", decides(CartCommand::class.java, interfaceKind)) {
            decide<CartCommand> { _, _ -> Decision.NoOp }
        },
        Row("decide of a sealed class", decides(SealedCommand::class.java, abstractKind)) {
            decide<SealedCommand> { _, _ -> Decision.NoOp }
        },
        Row("decide of an abstract class", decides(AbstractCommand::class.java, abstractKind)) {
            decide<AbstractCommand> { _, _ -> Decision.NoOp }
        },
        Row("decide of a plain interface", decides(PlainCommand::class.java, interfaceKind)) {
            decide<PlainCommand> { _, _ -> Decision.NoOp }
        },
        Row("a suspending decide of a sealed interface", decides(CartCommand::class.java, interfaceKind)) {
            decideSuspending<CartCommand> { _, _ -> Decision.NoOp }
        },
        Row("a blocking decide of an interface by its class", decides(PlainCommand::class.java, interfaceKind)) {
            decideBlocking(PlainCommand::class.java) { _, _ -> Decision.NoOp }
        },
        Row("evolve of a sealed interface", evolves(CartEvent::class.java, interfaceKind)) {
            evolve<CartEvent> { }
        },
        Row("evolve of an abstract class, reading the commit", evolves(AbstractEvent::class.java, abstractKind)) {
            evolve<AbstractEvent> { _, _ -> }
        },
        Row("decide of Any", decides(Any::class.java, "the class Any")) {
            decide<Any> { _, _ -> Decision.NoOp }
        },
        Row("decide of the admitted command", decides(Command::class.java, "the admitted Command")) {
            decide<Command<AddItem>> { _, _ -> Decision.NoOp }
        },
        Row("evolve of Any", evolves(Any::class.java, "the class Any")) {
            evolve<Any> { }
        },
        Row("an after hook including an interface", afterNames(CartCommand::class.java)) {
            decide<AddItem> { _, _ -> Decision.NoOp }
            after(include = setOf(CartCommand::class.java)) { _, _ -> emptyList() }
        },
        Row("an after hook excluding a command the model does not decide", afterNames(RemoveItem::class.java)) {
            decide<AddItem> { _, _ -> Decision.NoOp }
            afterSuspending(exclude = setOf(RemoveItem::class.java)) { _, _ -> emptyList() }
        },
        Row("an after hook naming its commands and a system command", null) {
            decide<AddItem> { _, _ -> Decision.NoOp }
            afterBlocking(include = setOf(AddItem::class.java, DeleteAggregate::class.java)) { _, _ -> emptyList() }
        },
        // Admission finds a mounted command by its name and reads its body as its class, a polymorphic one included,
        // so a mounted sealed parent is not refused.
        Row("a mounted sealed interface", null) {
            decide<AddItem> { _, _ -> Decision.NoOp }
            mount<SealedMount>()
        },
        Row("a hierarchy decided and evolved per concrete class", null) {
            decide<AddItem> { _, body -> Decision.events(ItemAdded(body.sku)) }
            decide<RemoveItem> { _, _ -> Decision.NoOp }
            decide<Clear> { _, _ -> Decision.NoOp }
            evolve<ItemAdded> { }
        },
    )

    @TestFactory
    fun `a model should be built only when the kernel can look up each key it declares`() = rows.map { row ->
        DynamicTest.dynamicTest(row.name) {
            val build = {
                aggregate<Cart>("shop", "cart") {
                    initial { Cart(it.id) }
                    row.block(this)
                }
            }
            if (row.refusal == null) {
                build().decider(AddItem::class.java).assert().isNotNull()
            } else {
                assertThrows<IllegalArgumentException> { build() }.message.assert().isEqualTo(row.refusal)
            }
        }
    }
}
