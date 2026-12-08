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

package me.ahoo.wow.viewstore.api

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test

class ViewWireRecordsTest {
    private fun systemView(title: String = "All"): SystemView = SystemView.of(
        id = "v-1",
        definitionId = "orders",
        title = title,
        kind = ViewKind.RECORD,
        revision = "abc123",
        config = mapOf("kind" to "record"),
    )

    private fun viewEntry(title: String = "All"): ViewEntry = ViewEntry.of(
        id = "v-1",
        definitionId = "orders",
        title = title,
        kind = ViewKind.RECORD,
        scope = ViewAudience.PERSONAL,
        revision = "1",
        config = mapOf("kind" to "record"),
    )

    @Test
    fun `SystemView of constructs a value with defaults, value equality and no data-class members`() {
        val one = systemView()
        val same = systemView()
        val other = systemView(title = "Other")

        one.assert().isEqualTo(one)
        one.assert().isEqualTo(same)
        one.hashCode().assert().isEqualTo(same.hashCode())
        one.assert().isNotEqualTo(other)
        one.assert().isNotEqualTo("not-a-view")
        one.toString().assert().contains("id=v-1").contains("source=CONFIGURED")
        one.scope.assert().isEqualTo(ViewAudience.SYSTEM)
        one.source.assert().isEqualTo(SystemViewSource.CONFIGURED)
        one.version.assert().isNull()

        val methods = SystemView::class.java.declaredMethods.map { it.name }.toSet()
        methods.none { it == "copy" || it.startsWith("component") }.assert().isTrue()
    }

    @Test
    fun `ViewEntry of constructs a value with defaults, value equality and no data-class members`() {
        val one = viewEntry()
        val same = viewEntry()
        val other = viewEntry(title = "Other")

        one.assert().isEqualTo(one)
        one.assert().isEqualTo(same)
        one.hashCode().assert().isEqualTo(same.hashCode())
        one.assert().isNotEqualTo(other)
        one.assert().isNotEqualTo("not-an-entry")
        one.toString().assert().contains("id=v-1").contains("scope=PERSONAL")
        one.version.assert().isNull()
        one.source.assert().isNull()

        val methods = ViewEntry::class.java.declaredMethods.map { it.name }.toSet()
        methods.none { it == "copy" || it.startsWith("component") }.assert().isTrue()
    }

    @Test
    fun `SystemViewList of copies views, has value equality and no data-class members`() {
        val mutable = mutableListOf(systemView())
        val one = SystemViewList.of(mutable)
        val same = SystemViewList.of(listOf(systemView()))
        val other = SystemViewList.of(listOf(systemView(title = "Other")))
        mutable.clear()

        one.views.assert().containsExactly(systemView())
        one.assert().isEqualTo(one)
        one.assert().isEqualTo(same)
        one.hashCode().assert().isEqualTo(same.hashCode())
        one.assert().isNotEqualTo(other)
        one.assert().isNotEqualTo("not-a-list")
        one.toString().assert().contains("views=").contains("id=v-1")

        val methods = SystemViewList::class.java.declaredMethods.map { it.name }.toSet()
        methods.none { it == "copy" || it.startsWith("component") }.assert().isTrue()
    }
}
