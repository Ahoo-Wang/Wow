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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.generate.SchemaType
import me.ahoo.wow.manifest.tools.generate.SchemaTypes
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Where Jackson finds a type id more widely than on the type itself (#7299's review): through a supertype, on the
 * property, and for a type of type arguments. Each is described as Wow's JSON writes it, or refused by name; none as
 * its declared type alone.
 */
class InheritedTypeIdsTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Shape {
        /** A sealed subtype that declares no type id: it inherits its base's. */
        sealed interface Round : Shape {
            data class Circle(val radius: Int) : Round

            data class Ellipse(val a: Int, val b: Int) : Round
        }

        data class Square(val side: Int) : Shape
    }

    /** An annotated interface that is not sealed, and a sealed class, not annotated, that implements it. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    interface Tagged

    sealed class Token : Tagged {
        data class Word(val text: String) : Token()

        data class Number(val value: Int) : Token()
    }

    data class Plan(val shape: Shape, val round: Shape.Round, val token: Token, val circle: Shape.Round.Circle)

    private fun complete(state: Class<*>): Map<String, Any?> =
        SchemaIntrospector(javaClass.classLoader).complete(stateFragment(state)).defs

    /** The discriminator under `kind` of [value], as Wow's JSON writes it as a value of [declared]. */
    private fun written(value: Any, declared: Class<*>): String =
        StateJson.mapper.readTree(StateJson.mapper.writerFor(declared).writeValueAsString(value))["kind"].asString()

    private fun discriminators(defs: Map<String, Any?>, name: String): List<Any?> =
        Polymorphs.alternatives(defs, Polymorphs.property(defs, Plan::class.java, name))
            .map { Polymorphs.constOf(it, "kind") }

    @Test
    fun `a sealed subtype of an annotated base should be described by its leaves, as Wow's JSON writes them`() {
        // Before, the type id found on the base made the generator describe `Round` as a subtype of it, alone; and a
        // leaf of `Round` carried no discriminator, the generator looking for a type id no further than the
        // interfaces a class declares.
        val defs = complete(Plan::class.java)
        discriminators(defs, "shape").assert().containsExactlyInAnyOrder(
            written(Shape.Round.Circle(1), Shape::class.java),
            written(Shape.Round.Ellipse(1, 2), Shape::class.java),
            written(Shape.Square(1), Shape::class.java),
        )
        discriminators(defs, "round").assert().containsExactlyInAnyOrder(
            written(Shape.Round.Circle(1), Shape.Round::class.java),
            written(Shape.Round.Ellipse(1, 2), Shape.Round::class.java),
        )
    }

    @Test
    fun `a sealed class that inherits its type id from an interface should be described by its subclasses`() {
        val defs = complete(Plan::class.java)
        discriminators(defs, "token").assert().containsExactlyInAnyOrder(
            written(Token.Word("w"), Token::class.java),
            written(Token.Number(1), Token::class.java),
        )
    }

    @Test
    fun `a leaf held as itself should carry the discriminator Wow's JSON writes with it`() {
        val defs = complete(Plan::class.java)
        val circle = Polymorphs.property(defs, Plan::class.java, "circle")
        Polymorphs.constOf(circle, "kind").assert()
            .isEqualTo(written(Shape.Round.Circle(1), Shape.Round.Circle::class.java))
    }

    /** Two type ids a class inherits, its superclass's and its interface's: Jackson takes its interface's first. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
    abstract class Classed

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    interface Named

    data class Both(val x: Int) : Classed(), Named

    data class Couple(val both: Both)

    @Test
    fun `a class of two inherited type ids should carry the one Jackson writes`() {
        val defs = complete(Couple::class.java)
        Polymorphs.constOf(Polymorphs.property(defs, Couple::class.java, "both"), "kind").assert()
            .isEqualTo(written(Both(1), Both::class.java))
    }

    /** A property that declares a type id itself, of a type whose values the build cannot know. */
    data class Envelope(@field:JsonTypeInfo(use = JsonTypeInfo.Id.CLASS) val payload: Any)

    /** The same on a property of an interface type. */
    interface Note

    data class Memo(@field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind") val note: Note)

    /** An open class that inherits its type id and lists no subtypes of its own. */
    open class Annotation : Tagged

    data class Page(val annotation: Annotation)

    @Test
    fun `a type id on the property, or inherited by an open class, should fail the generation, naming the property`() {
        val property = "the property declares a type id (@JsonTypeInfo) itself and lists no subtypes, which the " +
            "generator describes as its declared type alone: declare the type id and its subtypes on the type"
        assertThrows<IllegalStateException> { complete(Envelope::class.java) }.message.assert()
            .contains("${Envelope::class.java.name}.payload (java.lang.Object): $property")
        assertThrows<IllegalStateException> { complete(Memo::class.java) }.message.assert()
            .contains("${Memo::class.java.name}.note (${Note::class.java.name}): $property")
        assertThrows<IllegalStateException> { complete(Page::class.java) }.message.assert().contains(
            "${Page::class.java.name}.annotation (${Annotation::class.java.name}): it has the type id " +
                "${Tagged::class.java.name} declares (@JsonTypeInfo) and lists no subtypes of its own",
        )
    }

    /** A property's own type id a schema can describe: its subtypes listed with it, on a final class, or none. */
    data class Sticky(val text: String) : Note

    data class Board(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(Sticky::class, name = "sticky"))
        val note: Note,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
        val circle: Shape.Round.Circle,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
        val bare: Shape.Round.Circle,
    )

    /** A final class of a property's own type id no schema can name. */
    data class Badge(@field:JsonTypeInfo(use = JsonTypeInfo.Id.MINIMAL_CLASS) val circle: Shape.Round.Circle)

    @Test
    fun `a type id on the property a schema can describe should be described as Wow's JSON writes it`() {
        val defs = complete(Board::class.java)
        val board = StateJson.mapper.readTree(
            StateJson.mapper.writeValueAsString(Board(Sticky("s"), Shape.Round.Circle(1), Shape.Round.Circle(2)))
        )
        val note = Polymorphs.property(defs, Board::class.java, "note")
        note["x-wow-type-id"].assert().isEqualTo(mapOf("property" to "kind"))
        Polymorphs.alternatives(defs, note).map { Polymorphs.constOf(it, "kind") }.assert()
            .containsExactly(board["note"]["kind"].asString())
        // The property's own schema: its type id stands beside the reference to its class's.
        val holder = Polymorphs.resolved(
            defs,
            SchemaIntrospectorFixtures.defOf(Manifest(defs = defs), Board::class.java)
        )
        val properties = holder["properties"] as Map<*, *>
        Polymorphs.constOf(properties["circle"] as Map<*, *>, "@class").assert()
            .isEqualTo(board["circle"]["@class"].asString())
        // `NONE` turns the type id off: the value is written without one, and described without one.
        board["bare"].has("kind").assert().isFalse()
        Polymorphs.constOf(Polymorphs.resolved(defs, properties["bare"] as Map<*, *>), "kind").assert().isNull()
        assertThrows<IllegalStateException> { complete(Badge::class.java) }.message.assert().contains(
            "${Badge::class.java.name}.circle (${Shape.Round.Circle::class.java.name}): its type id " +
                "(use = MINIMAL_CLASS, include = PROPERTY) is one no schema can name",
        )
    }

    /** A sealed type of a type argument: a value held as `Outcome<Money>` is an `Ok<Money>` or a `Failed`. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface Outcome<out T> {
        data class Ok<T>(val value: T) : Outcome<T>

        data class Failed(val reason: String) : Outcome<Nothing>
    }

    data class Money(val amount: Long)

    data class SensitiveMoney(
        @field:Sensitive(level = SensitivityLevel.CONFIDENTIAL) val account: String,
        val amount: Long,
    )

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface ContainerOutcome<out T> {
        data class Page<T>(val items: List<T>) : ContainerOutcome<List<T>>

        data class Empty(val reason: String) : ContainerOutcome<Nothing>
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface ArrayOutcome<out T> {
        data class Batch<T>(val items: Array<T>) : ArrayOutcome<Array<T>>

        data class Empty(val reason: String) : ArrayOutcome<Nothing>
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    sealed interface NullableListOutcome<out T> {
        data class Page<T>(val items: List<T>) : NullableListOutcome<List<T>?>

        data class Empty(val reason: String) : NullableListOutcome<Nothing>
    }

    data class NullablePageLedger(
        val last: ContainerOutcome<List<SensitiveMoney>?>,
        val pages: List<ContainerOutcome<List<SensitiveMoney>?>>,
    )

    data class Ledger(val last: Outcome<Money>)

    /** An open class of a type id, whose values the build cannot know, held as a sealed type's type argument. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    open class Receipt

    data class Archive(val last: Outcome<Receipt>)

    @Test
    fun `a sealed type of a type argument should be described with its argument, not erased`() {
        val defs = complete(Ledger::class.java)
        val alternatives = Polymorphs.alternatives(defs, Polymorphs.property(defs, Ledger::class.java, "last"))
        val ok = alternatives.single {
            Polymorphs.constOf(it, "kind") == written(Outcome.Ok(Money(1)), Outcome::class.java)
        }
        // The value is a Money, which declares its amount, where an erased `T` would be any value.
        ok.containsKey("allOf").assert().isFalse()
        val value = (ok["properties"] as Map<*, *>)["value"] as Map<*, *>
        val money = Polymorphs.resolved(defs, value)
        (money["properties"] as? Map<*, *>).orEmpty().keys.assert().containsExactly("amount")
        alternatives.map { Polymorphs.constOf(it, "kind") }.assert().containsExactlyInAnyOrder(
            written(Outcome.Ok(Money(1)), Outcome::class.java),
            written(Outcome.Failed("r"), Outcome::class.java),
        )
        defs.keys.filter { it.startsWith(Outcome::class.java.name) }.forEach {
            Manifest.schemaRef(it).assert().doesNotContain("java.lang.Object")
        }
    }

    @Test
    fun `a sealed type given a nullable container argument should bind its branch and keep sensitive marks`() {
        val pageKind = written(ContainerOutcome.Page(listOf(SensitiveMoney("a", 1))), ContainerOutcome::class.java)
        val defs = complete(NullablePageLedger::class.java)
        val direct = Polymorphs.alternatives(defs, Polymorphs.property(defs, NullablePageLedger::class.java, "last"))
        assertPageKeepsSensitiveAccount(defs, direct, pageKind)

        val listed = Polymorphs.alternatives(defs, Polymorphs.property(defs, NullablePageLedger::class.java, "pages"))
        assertPageKeepsSensitiveAccount(defs, listed, pageKind)

        val arrayArg = SchemaType(
            ArrayOutcome::class.java,
            listOf(SchemaType.nullableOf(SchemaTypes.of(Array<SensitiveMoney>::class.java))),
        )
        SchemaTypes.subtypeOf(arrayArg, ArrayOutcome.Batch::class.java).arguments.single().raw
            .assert().isEqualTo(SensitiveMoney::class.java)
        val mismatchedArray = SchemaType(
            ContainerOutcome::class.java,
            listOf(SchemaTypes.of(Array<SensitiveMoney>::class.java)),
        )
        SchemaTypes.subtypeOf(mismatchedArray, ContainerOutcome.Page::class.java).arguments.single().raw
            .assert().isEqualTo(Any::class.java)

        val javaKind = written(
            NullableListOutcome.Page(listOf(SensitiveMoney("a", 1))),
            NullableListOutcome::class.java,
        )
        val fromJava = complete(JavaNullableOutcomeHolder::class.java)
        val javaUnion = Polymorphs.alternatives(
            fromJava,
            Polymorphs.property(fromJava, JavaNullableOutcomeHolder::class.java, "last"),
        ).single { it["type"] != "null" }
        assertPageKeepsSensitiveAccount(fromJava, Polymorphs.alternatives(fromJava, javaUnion), javaKind)
    }

    @Suppress("UNCHECKED_CAST")
    private fun assertPageKeepsSensitiveAccount(
        defs: Map<String, Any?>,
        alternatives: List<Map<*, *>>,
        branchKind: String,
    ) {
        val page = alternatives.single { Polymorphs.constOf(it, "kind") == branchKind }
        page.containsKey("allOf").assert().isFalse()
        val itemsProp = (page["properties"] as Map<*, *>)["items"] as Map<*, *>
        val itemSchema = Polymorphs.resolved(defs, itemsProp["items"] as Map<*, *>)
        val account = (itemSchema["properties"] as Map<*, *>)["account"] as Map<*, *>
        account["x-wow-sensitive"].assert().isNotNull()
    }

    @Test
    fun `a type argument of a sealed type should be looked into, as Wow's JSON writes it`() {
        // A walk of the erased `Ok<T>` would meet a `value` of any value, and look no further.
        assertThrows<IllegalStateException> { complete(Archive::class.java) }.message.assert().contains(
            "${Archive::class.java.name}.last<Ok>.value (${Receipt::class.java.name}): it declares a type id",
        )
    }

    /** A subtype a property lists itself, holding an open class of a type id whose values the build cannot know. */
    data class Folder(val receipt: Receipt) : Note

    data class Cabinet(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(Folder::class, name = "folder"))
        val note: Note,
    )

    /** The same where the type is met first without them, by a property that lists none. */
    data class Shelf(
        val plain: Note,
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(Folder::class, name = "folder"))
        val note: Note,
    )

    /** The same for the elements of a list, which the property's type id and subtypes are Jackson's for. */
    data class Drawer(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
        @field:JsonSubTypes(JsonSubTypes.Type(Folder::class, name = "folder"))
        val notes: List<Note>,
    )

    /** The same for a property of any value. */
    data class Crate(
        @field:JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
        @field:JsonSubTypes(JsonSubTypes.Type(Folder::class))
        val payload: Any,
    )

    @Test
    fun `a subtype a property lists itself should be looked into, as Wow's JSON writes it`() {
        // A walk of the property's type alone would not meet `Folder`: nothing would be refused.
        val held = mapOf(
            Cabinet::class.java to "note",
            Shelf::class.java to "note",
            Drawer::class.java to "notes[]",
            Crate::class.java to "payload",
        )
        held.forEach { (holder, path) ->
            assertThrows<IllegalStateException> { complete(holder) }.message.assert().contains(
                "${holder.name}.$path<Folder>.receipt (${Receipt::class.java.name}): it declares a type id",
            )
        }
    }
}
