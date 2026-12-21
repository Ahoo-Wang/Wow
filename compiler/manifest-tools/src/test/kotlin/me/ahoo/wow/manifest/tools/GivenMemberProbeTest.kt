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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.probe.GivenMemberProbe
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test

/** Direct behavioral tests for [GivenMemberProbe] across Kotlin and Java constructor shapes (#10175). */
class GivenMemberProbeTest {
    class SecondaryOnly {
        val sku: String

        constructor(sku: String) {
            this.sku = sku
        }
    }

    class OwnDerived(val sku: String = "") {
        val size: Int = sku.length
    }

    open class BaseConstant(val fixed: Int = 7)

    class SubUnbuildable(val code: UpCode) : BaseConstant(7)

    class SubConstantWithMixedParams(
        val code: UpCode? = null,
        val mode: String = "ok",
    ) : BaseConstant(7) {
        init {
            require(mode == "ok")
        }
    }

    open class BaseValue(val note: String? = "init")

    class SubThrowingOnChange(val sku: String = "", memo: String? = "init") : BaseValue(memo) {
        fun getExploding(): String {
            if (note != "init") error("cannot serialize")
            return sku
        }
    }

    class SubMixedForward(
        val code: UpCode? = null,
        val mode: String = "ok",
        memo: String? = "init",
    ) : BaseValue(memo) {
        init {
            require(mode == "ok")
        }
    }

    private fun typeOf(clazz: Class<*>) = StateJson.mapper.constructType(clazz)

    @Test
    fun `roundTripsGiven honors matchByEffect default and handles unbuildable or non-matching Kotlin shapes`() {
        val inherited = typeOf(ErRenamedInherited::class.java)
        val readTotal: (Any) -> Any? = { (it as ErRenamedInherited).total }
        GivenMemberProbe.roundTripsGiven(inherited, "total", readTotal).assert().isNull()
        GivenMemberProbe.roundTripsGiven(inherited, "total", readTotal, matchByEffect = true).assert().isEqualTo(false)

        GivenMemberProbe.roundTripsGiven(
            typeOf(SubUnbuildable::class.java),
            "fixed",
            { (it as BaseConstant).fixed },
            matchByEffect = true,
        ).assert().isNull()

        GivenMemberProbe.roundTripsGiven(
            typeOf(SubConstantWithMixedParams::class.java),
            "fixed",
            { (it as BaseConstant).fixed },
            matchByEffect = true,
        ).assert().isNull()

        GivenMemberProbe.roundTripsGiven(
            typeOf(SubThrowingOnChange::class.java),
            "note",
            { (it as BaseValue).note },
            matchByEffect = true,
        ).assert().isNull()
    }

    @Test
    fun `givenSlot handles Kotlin primary, inherited, unbuildable, and non-matching shapes`() {
        val stringType = typeOf(String::class.java)
        val intType = typeOf(Int::class.java)

        GivenMemberProbe.givenSlot(
            typeOf(SecondaryOnly::class.java),
            SecondaryOnly::class.java,
            "sku",
            stringType,
            null,
            false,
        ) { (it as SecondaryOnly).sku }.assert().isNull()

        GivenMemberProbe.givenSlot(
            typeOf(OwnDerived::class.java),
            OwnDerived::class.java,
            "size",
            intType,
            null,
            false,
        ) { (it as OwnDerived).size }.assert().isNull()

        GivenMemberProbe.givenSlot(
            typeOf(SubUnbuildable::class.java),
            BaseConstant::class.java,
            "fixed",
            intType,
            null,
            false,
        ) { (it as BaseConstant).fixed }.assert().isNull()

        GivenMemberProbe.givenSlot(
            typeOf(SubConstantWithMixedParams::class.java),
            BaseConstant::class.java,
            "fixed",
            intType,
            null,
            false,
        ) { (it as BaseConstant).fixed }.assert().isNull()

        val slot = GivenMemberProbe.givenSlot(
            typeOf(SubMixedForward::class.java),
            BaseValue::class.java,
            "note",
            stringType,
            null,
            true,
        ) { (it as BaseValue).note }
        slot.assert().isNotNull()
        val built = slot!!.make("custom")
        built.assert().isNotNull()
        slot.read(built!!).assert().isEqualTo("custom")
    }

    @Test
    fun `roundTripsGiven and givenSlot return null for unconstructible or non-matching Java shapes`() {
        val intType = typeOf(Int::class.java)

        GivenMemberProbe.roundTripsGiven(
            typeOf(JavaEventRetentionFixtures.JavaNoParamCtor::class.java),
            "fixed",
            { (it as JavaEventRetentionFixtures.JavaNoParamCtor).fixed },
        ).assert().isNull()
        GivenMemberProbe.givenSlot(
            typeOf(JavaEventRetentionFixtures.JavaNoParamCtor::class.java),
            JavaEventRetentionFixtures.JavaNoParamCtor::class.java,
            "fixed",
            intType,
            null,
            false,
        ) { (it as JavaEventRetentionFixtures.JavaNoParamCtor).fixed }.assert().isNull()

        GivenMemberProbe.roundTripsGiven(
            typeOf(JavaEventRetentionFixtures.JavaThrowingCtor::class.java),
            "value",
            { (it as JavaEventRetentionFixtures.JavaThrowingCtor).value },
        ).assert().isNull()

        GivenMemberProbe.roundTripsGiven(
            typeOf(JavaEventRetentionFixtures.JavaConstantField::class.java),
            "fixed",
            { (it as JavaEventRetentionFixtures.JavaConstantField).fixed },
        ).assert().isNull()
        GivenMemberProbe.givenSlot(
            typeOf(JavaEventRetentionFixtures.JavaConstantField::class.java),
            JavaEventRetentionFixtures.JavaConstantField::class.java,
            "fixed",
            intType,
            null,
            false,
        ) { (it as JavaEventRetentionFixtures.JavaConstantField).fixed }.assert().isNull()
    }

    @Test
    fun `roundTripsGiven and givenSlot handle Java serialization failures and mixed constructor parameters`() {
        val stringType = typeOf(String::class.java)

        GivenMemberProbe.roundTripsGiven(
            typeOf(JavaEventRetentionFixtures.JavaUnserializableOnChange::class.java),
            "total",
            { (it as JavaEventRetentionFixtures.JavaUnserializableOnChange).rawTotal() },
        ).assert().isNull()

        val mixedType = typeOf(JavaEventRetentionFixtures.JavaMixedCtor::class.java)
        val readNote: (Any) -> Any? = { (it as JavaEventRetentionFixtures.JavaMixedCtor).note }
        GivenMemberProbe.roundTripsGiven(mixedType, "missing", readNote).assert().isNull()
        val slot = GivenMemberProbe.givenSlot(
            mixedType,
            JavaEventRetentionFixtures.JavaMixedCtor::class.java,
            "missing",
            stringType,
            null,
            true,
            readNote,
        )
        slot.assert().isNotNull()
        val built = slot!!.make("fresh")
        built.assert().isNotNull()
        slot.read(built!!).assert().isEqualTo("x-fresh")
        slot.baseline().assert().isNotNull()
    }
}
