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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.spi.json.StateJson
import tools.jackson.databind.JsonNode
import java.util.Optional

// The shapes of ValueShapesTest (#7819): each value type, then each value type held at each position, one class each
// (`Vs<Shape><Position>`), the sensitive value written being SENSITIVE.

/** The sensitive text every sample writes, which the walk looks for. */
const val SENSITIVE = "N-1"

/** A card, whose number is sensitive. */
fun vsCard(): ExtraCard = ExtraCard("h", SENSITIVE)

/** A value class over a class with a sensitive property. */
@JvmInline
value class VsHolder(val card: ExtraCard)

/** A value class over a class that holds the sensitive class one level down. */
@JvmInline
value class VsWallet(val wallet: ExtraWallet)

/** A value class over a list of cards. */
@JvmInline
value class VsCards(val cards: List<ExtraCard>)

/** A value class over a map of cards. */
@JvmInline
value class VsCardMap(val cards: Map<String, ExtraCard>)

/** A value class over a reference to a card. */
@JvmInline
value class VsCardRef(val card: Optional<ExtraCard>)

/** A generic value class, its value of its type parameter, held as `VsBox<ExtraCard>`. */
@JvmInline
value class VsBox<T>(val value: T)

/** A value class over a value class over a card. */
@JvmInline
value class VsTwice(val holder: VsHolder)

/** A class written by its `@JsonValue` getter, which returns a card. */
class VsValued(@get:JsonValue val card: ExtraCard)

/** A class written by its `@JsonValue` field, a card. */
class VsFieldValued(@field:JsonValue val card: ExtraCard)

/** An interface whose `@JsonValue` getter returns a card. */
interface VsValuedModel {
    @get:JsonValue
    val card: ExtraCard
}

/** A class written by the getter of an interface's `@JsonValue`, which returns a card. */
class VsInterfaceValued(override val card: ExtraCard) : VsValuedModel

/** A class written by its `@JsonValue` getter, which returns a list of cards. */
class VsListValued(@get:JsonValue val cards: List<ExtraCard>)

/** A class written by its `@JsonValue` getter, which returns a map of cards. */
class VsMapValued(@get:JsonValue val cards: Map<String, ExtraCard>)

/** A sensitive value type written by its `@JsonValue` getter, which returns a string: declared, or stopped on. */
class VsText(@get:JsonValue @get:Sensitive(SensitivityLevel.CONFIDENTIAL) val text: String)

// VsHolder
class VsHolderProperty(val sku: String, val v: VsHolder)
class VsHolderNullable(val sku: String, val v: VsHolder?)
class VsHolderComputed(val sku: String) {
    val v: VsHolder get() = VsHolder(vsCard())
}
class VsHolderList(val sku: String, val v: List<VsHolder>)
class VsHolderSet(val sku: String, val v: Set<VsHolder>)
class VsHolderArray(val sku: String, val v: Array<VsHolder>)
class VsHolderMapValue(val sku: String, val v: Map<String, VsHolder>)
class VsHolderNullableElement(val sku: String, val v: List<VsHolder?>)
class VsHolderTypeArgument(val sku: String, val v: Page<VsHolder>)
class VsHolderReference(val sku: String, val v: Optional<VsHolder>)
class VsHolderExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsHolder> get() = mapOf("a" to VsHolder(vsCard()))
}

// VsWallet
class VsWalletProperty(val sku: String, val v: VsWallet)
class VsWalletNullable(val sku: String, val v: VsWallet?)
class VsWalletComputed(val sku: String) {
    val v: VsWallet get() = VsWallet(ExtraWallet("w", vsCard()))
}
class VsWalletList(val sku: String, val v: List<VsWallet>)
class VsWalletSet(val sku: String, val v: Set<VsWallet>)
class VsWalletArray(val sku: String, val v: Array<VsWallet>)
class VsWalletMapValue(val sku: String, val v: Map<String, VsWallet>)
class VsWalletNullableElement(val sku: String, val v: List<VsWallet?>)
class VsWalletTypeArgument(val sku: String, val v: Page<VsWallet>)
class VsWalletReference(val sku: String, val v: Optional<VsWallet>)
class VsWalletExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsWallet> get() = mapOf("a" to VsWallet(ExtraWallet("w", vsCard())))
}

// VsCards
class VsCardsProperty(val sku: String, val v: VsCards)
class VsCardsNullable(val sku: String, val v: VsCards?)
class VsCardsComputed(val sku: String) {
    val v: VsCards get() = VsCards(listOf(vsCard()))
}
class VsCardsList(val sku: String, val v: List<VsCards>)
class VsCardsSet(val sku: String, val v: Set<VsCards>)
class VsCardsArray(val sku: String, val v: Array<VsCards>)
class VsCardsMapValue(val sku: String, val v: Map<String, VsCards>)
class VsCardsNullableElement(val sku: String, val v: List<VsCards?>)
class VsCardsTypeArgument(val sku: String, val v: Page<VsCards>)
class VsCardsReference(val sku: String, val v: Optional<VsCards>)
class VsCardsExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsCards> get() = mapOf("a" to VsCards(listOf(vsCard())))
}

// VsCardMap
class VsCardMapProperty(val sku: String, val v: VsCardMap)
class VsCardMapNullable(val sku: String, val v: VsCardMap?)
class VsCardMapComputed(val sku: String) {
    val v: VsCardMap get() = VsCardMap(mapOf("a" to vsCard()))
}
class VsCardMapList(val sku: String, val v: List<VsCardMap>)
class VsCardMapSet(val sku: String, val v: Set<VsCardMap>)
class VsCardMapArray(val sku: String, val v: Array<VsCardMap>)
class VsCardMapMapValue(val sku: String, val v: Map<String, VsCardMap>)
class VsCardMapNullableElement(val sku: String, val v: List<VsCardMap?>)
class VsCardMapTypeArgument(val sku: String, val v: Page<VsCardMap>)
class VsCardMapReference(val sku: String, val v: Optional<VsCardMap>)
class VsCardMapExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsCardMap> get() = mapOf("a" to VsCardMap(mapOf("a" to vsCard())))
}

// VsCardRef
class VsCardRefProperty(val sku: String, val v: VsCardRef)
class VsCardRefNullable(val sku: String, val v: VsCardRef?)
class VsCardRefComputed(val sku: String) {
    val v: VsCardRef get() = VsCardRef(Optional.of(vsCard()))
}
class VsCardRefList(val sku: String, val v: List<VsCardRef>)
class VsCardRefSet(val sku: String, val v: Set<VsCardRef>)
class VsCardRefArray(val sku: String, val v: Array<VsCardRef>)
class VsCardRefMapValue(val sku: String, val v: Map<String, VsCardRef>)
class VsCardRefNullableElement(val sku: String, val v: List<VsCardRef?>)
class VsCardRefTypeArgument(val sku: String, val v: Page<VsCardRef>)
class VsCardRefReference(val sku: String, val v: Optional<VsCardRef>)
class VsCardRefExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsCardRef> get() = mapOf("a" to VsCardRef(Optional.of(vsCard())))
}

// VsBox<ExtraCard>
class VsBoxProperty(val sku: String, val v: VsBox<ExtraCard>)
class VsBoxNullable(val sku: String, val v: VsBox<ExtraCard>?)
class VsBoxComputed(val sku: String) {
    val v: VsBox<ExtraCard> get() = VsBox(vsCard())
}
class VsBoxList(val sku: String, val v: List<VsBox<ExtraCard>>)
class VsBoxSet(val sku: String, val v: Set<VsBox<ExtraCard>>)
class VsBoxArray(val sku: String, val v: Array<VsBox<ExtraCard>>)
class VsBoxMapValue(val sku: String, val v: Map<String, VsBox<ExtraCard>>)
class VsBoxNullableElement(val sku: String, val v: List<VsBox<ExtraCard>?>)
class VsBoxTypeArgument(val sku: String, val v: Page<VsBox<ExtraCard>>)
class VsBoxReference(val sku: String, val v: Optional<VsBox<ExtraCard>>)
class VsBoxExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsBox<ExtraCard>> get() = mapOf("a" to VsBox(vsCard()))
}

// VsTwice
class VsTwiceProperty(val sku: String, val v: VsTwice)
class VsTwiceNullable(val sku: String, val v: VsTwice?)
class VsTwiceComputed(val sku: String) {
    val v: VsTwice get() = VsTwice(VsHolder(vsCard()))
}
class VsTwiceList(val sku: String, val v: List<VsTwice>)
class VsTwiceSet(val sku: String, val v: Set<VsTwice>)
class VsTwiceArray(val sku: String, val v: Array<VsTwice>)
class VsTwiceMapValue(val sku: String, val v: Map<String, VsTwice>)
class VsTwiceNullableElement(val sku: String, val v: List<VsTwice?>)
class VsTwiceTypeArgument(val sku: String, val v: Page<VsTwice>)
class VsTwiceReference(val sku: String, val v: Optional<VsTwice>)
class VsTwiceExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsTwice> get() = mapOf("a" to VsTwice(VsHolder(vsCard())))
}

// VsValued
class VsValuedProperty(val sku: String, val v: VsValued)
class VsValuedNullable(val sku: String, val v: VsValued?)
class VsValuedComputed(val sku: String) {
    val v: VsValued get() = VsValued(vsCard())
}
class VsValuedList(val sku: String, val v: List<VsValued>)
class VsValuedSet(val sku: String, val v: Set<VsValued>)
class VsValuedArray(val sku: String, val v: Array<VsValued>)
class VsValuedMapValue(val sku: String, val v: Map<String, VsValued>)
class VsValuedNullableElement(val sku: String, val v: List<VsValued?>)
class VsValuedTypeArgument(val sku: String, val v: Page<VsValued>)
class VsValuedReference(val sku: String, val v: Optional<VsValued>)
class VsValuedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsValued> get() = mapOf("a" to VsValued(vsCard()))
}

// VsFieldValued
class VsFieldValuedProperty(val sku: String, val v: VsFieldValued)
class VsFieldValuedNullable(val sku: String, val v: VsFieldValued?)
class VsFieldValuedComputed(val sku: String) {
    val v: VsFieldValued get() = VsFieldValued(vsCard())
}
class VsFieldValuedList(val sku: String, val v: List<VsFieldValued>)
class VsFieldValuedSet(val sku: String, val v: Set<VsFieldValued>)
class VsFieldValuedArray(val sku: String, val v: Array<VsFieldValued>)
class VsFieldValuedMapValue(val sku: String, val v: Map<String, VsFieldValued>)
class VsFieldValuedNullableElement(val sku: String, val v: List<VsFieldValued?>)
class VsFieldValuedTypeArgument(val sku: String, val v: Page<VsFieldValued>)
class VsFieldValuedReference(val sku: String, val v: Optional<VsFieldValued>)
class VsFieldValuedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsFieldValued> get() = mapOf("a" to VsFieldValued(vsCard()))
}

// VsInterfaceValued
class VsInterfaceValuedProperty(val sku: String, val v: VsInterfaceValued)
class VsInterfaceValuedNullable(val sku: String, val v: VsInterfaceValued?)
class VsInterfaceValuedComputed(val sku: String) {
    val v: VsInterfaceValued get() = VsInterfaceValued(vsCard())
}
class VsInterfaceValuedList(val sku: String, val v: List<VsInterfaceValued>)
class VsInterfaceValuedSet(val sku: String, val v: Set<VsInterfaceValued>)
class VsInterfaceValuedArray(val sku: String, val v: Array<VsInterfaceValued>)
class VsInterfaceValuedMapValue(val sku: String, val v: Map<String, VsInterfaceValued>)
class VsInterfaceValuedNullableElement(val sku: String, val v: List<VsInterfaceValued?>)
class VsInterfaceValuedTypeArgument(val sku: String, val v: Page<VsInterfaceValued>)
class VsInterfaceValuedReference(val sku: String, val v: Optional<VsInterfaceValued>)
class VsInterfaceValuedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsInterfaceValued> get() = mapOf("a" to VsInterfaceValued(vsCard()))
}

// VsListValued
class VsListValuedProperty(val sku: String, val v: VsListValued)
class VsListValuedNullable(val sku: String, val v: VsListValued?)
class VsListValuedComputed(val sku: String) {
    val v: VsListValued get() = VsListValued(listOf(vsCard()))
}
class VsListValuedList(val sku: String, val v: List<VsListValued>)
class VsListValuedSet(val sku: String, val v: Set<VsListValued>)
class VsListValuedArray(val sku: String, val v: Array<VsListValued>)
class VsListValuedMapValue(val sku: String, val v: Map<String, VsListValued>)
class VsListValuedNullableElement(val sku: String, val v: List<VsListValued?>)
class VsListValuedTypeArgument(val sku: String, val v: Page<VsListValued>)
class VsListValuedReference(val sku: String, val v: Optional<VsListValued>)
class VsListValuedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsListValued> get() = mapOf("a" to VsListValued(listOf(vsCard())))
}

// VsMapValued
class VsMapValuedProperty(val sku: String, val v: VsMapValued)
class VsMapValuedNullable(val sku: String, val v: VsMapValued?)
class VsMapValuedComputed(val sku: String) {
    val v: VsMapValued get() = VsMapValued(mapOf("a" to vsCard()))
}
class VsMapValuedList(val sku: String, val v: List<VsMapValued>)
class VsMapValuedSet(val sku: String, val v: Set<VsMapValued>)
class VsMapValuedArray(val sku: String, val v: Array<VsMapValued>)
class VsMapValuedMapValue(val sku: String, val v: Map<String, VsMapValued>)
class VsMapValuedNullableElement(val sku: String, val v: List<VsMapValued?>)
class VsMapValuedTypeArgument(val sku: String, val v: Page<VsMapValued>)
class VsMapValuedReference(val sku: String, val v: Optional<VsMapValued>)
class VsMapValuedExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsMapValued> get() = mapOf("a" to VsMapValued(mapOf("a" to vsCard())))
}

// VsText
class VsTextProperty(val sku: String, val v: VsText)
class VsTextNullable(val sku: String, val v: VsText?)
class VsTextComputed(val sku: String) {
    val v: VsText get() = VsText(SENSITIVE)
}
class VsTextList(val sku: String, val v: List<VsText>)
class VsTextSet(val sku: String, val v: Set<VsText>)
class VsTextArray(val sku: String, val v: Array<VsText>)
class VsTextMapValue(val sku: String, val v: Map<String, VsText>)
class VsTextNullableElement(val sku: String, val v: List<VsText?>)
class VsTextTypeArgument(val sku: String, val v: Page<VsText>)
class VsTextReference(val sku: String, val v: Optional<VsText>)
class VsTextExtras(val sku: String) {
    @get:JsonAnyGetter
    val extras: Map<String, VsText> get() = mapOf("a" to VsText(SENSITIVE))
}

// A generic value class through a value class, held with the type parameter of the class that holds it, and with
// platform classes alone.

/** A value class over a generic value class held with a card. */
@JvmInline
value class VsBoxed(val box: VsBox<ExtraCard>)

class VsBoxedProperty(val sku: String, val v: VsBoxed)

/** A class that holds the generic value class with a type parameter of its own. */
class VsBoxPage<T>(val box: VsBox<T>)

class VsBoxPageProperty(val sku: String, val v: VsBoxPage<String>)

/** Arguments that JSON itself tells: each reads back as itself. */
class VsBoxPlatformProperty(
    val sku: String,
    val text: VsBox<String>,
    val number: VsBox<Int>,
    val flag: VsBox<Boolean>,
    val texts: VsBox<List<String>>,
    val byName: VsBox<Map<String, List<Int>>>,
    val any: VsBox<*>,
    val kinds: VsBox<List<*>>,
    val anything: Any?,
    val page: Page<Any>,
)

/** Arguments that JSON does not tell, each only written, as it is described: any value. */
class VsBoxComputedProperty(val sku: String) {
    val texts: VsBox<List<Long>> get() = VsBox(listOf(1))
    val kind: VsBox<ExtraKind> get() = VsBox(ExtraKind.entries.first())
    val boxes: VsBox<VsBox<String>> get() = VsBox(VsBox("s"))
    val texts2: VsBox<Array<String>> get() = VsBox(arrayOf("s"))
    val tree: VsBox<JsonNode> get() = VsBox(StateJson.mapper.createObjectNode())
    val stars: VsBox<VsBox<*>> get() = VsBox(VsBox("s"))
    val phantom: VsBox<JavaHolders.Phantom<String>> get() = VsBox(JavaHolders.Phantom())
}

/** The generic value class held with a list of cards: a class of the application among the argument's arguments. */
class VsBoxListProperty(val sku: String, val v: VsBox<List<ExtraCard>>)

/** A Java class written by its `@JsonValue` method, a card, held as a property. */
class VsJavaValuedProperty(val sku: String, val v: JavaCardValue)

/** An interface whose `@JsonValue` getter returns a string, held as itself: Jackson writes the string. */
interface VsTextModel {
    @get:JsonValue
    val text: String
}

class VsTextModelProperty(val sku: String, val v: VsTextModel)

class VsValuedModelProperty(val sku: String, val v: VsValuedModel)
