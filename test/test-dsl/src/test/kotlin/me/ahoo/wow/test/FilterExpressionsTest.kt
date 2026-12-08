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

package me.ahoo.wow.test

import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.api.query.dsl.filter
import org.junit.jupiter.api.Test

class FilterExpressionsTest {
    private val status = QueryField.of<String>("state.status")
    private val warehouse = QueryField.of<String>("state.warehouseId")
    private val sku = QueryField.of<String>("state.sku")
    private val items = QueryField.of<List<Any>>("state.items")
    private val qty = QueryField.of<Int>("qty")

    @Test
    fun `flatten should return the leaf alone for a non-composite filter`() {
        val eq = EqualFilter.of(status, "OPEN")
        eq.flatten().assert().containsExactly(eq)
        MatchAllFilter.flatten().assert().containsExactly(MatchAllFilter)
    }

    @Test
    fun `flatten should walk nested And, Or, Nor, and ElementMatch trees in pre-order`() {
        val tenant = TenantIdFilter.of("acme")
        val eqOpen = EqualFilter.of(status, "OPEN")
        val eqPending = EqualFilter.of(status, "PENDING")
        val orNode = OrFilter.of(listOf(eqOpen, eqPending))
        val eqArchived = EqualFilter.of(status, "ARCHIVED")
        val norNode = NorFilter.of(listOf(eqArchived))
        val gtQty = GreaterThanFilter.of(qty, 5)
        val elemMatch = ElementMatchFilter.of(items, gtQty)
        val root = AndFilter.of(listOf(tenant, orNode, norNode, elemMatch))

        root.flatten().assert().containsExactly(
            root,
            tenant,
            orNode,
            eqOpen,
            eqPending,
            norNode,
            eqArchived,
            elemMatch,
            gtQty,
        )
    }

    @Test
    fun `findFilters should extract typed nodes from nested DSL filters despite redacted toString`() {
        val expr = filter {
            tenantId("acme")
            status eq "OPEN"
            or {
                warehouse eq "WH-1"
                warehouse eq "WH-2"
            }
            not {
                sku isIn listOf("BAD-1", "BAD-2")
            }
            items.elementMatch {
                qty gt 10
            }
        }

        // Production toString() redacts values; structural helpers inspect the typed AST cleanly.
        expr.toString().assert().doesNotContain("WH-1").doesNotContain("acme")

        expr.findFilters<EqualFilter>().map { it.value }.assert().containsExactly("OPEN", "WH-1", "WH-2")
        expr.findFilters<EqualFilter>(warehouse).map { it.value }.assert().containsExactly("WH-1", "WH-2")
        expr.findFilters<EqualFilter> { it.field == status }.map { it.value }.assert().containsExactly("OPEN")
        expr.findFilters<InFilter>().single().values.assert().containsExactly("BAD-1", "BAD-2")
        expr.findFilters<NorFilter>().assert().hasSize(1)
        expr.findFilters<GreaterThanFilter>(qty).single().value.assert().isEqualTo(10)
        expr.findFilters<FieldPredicate>()
            .map { it.field }
            .assert()
            .containsExactly(status, warehouse, warehouse, sku, items, qty)
    }

    @Test
    fun `findFilters should return empty list when no node matches`() {
        val expr = filter {
            status eq "OPEN"
        }

        expr.findFilters<InFilter>().assert().isEmpty()
        expr.findFilters<EqualFilter>(warehouse).assert().isEmpty()
        expr.findFilters<EqualFilter> { it.value == "CLOSED" }.assert().isEmpty()
    }

    @Test
    fun `findFilter should return first pre-order match or null when absent`() {
        val expr = filter {
            tenantId("acme")
            or {
                warehouse eq "WH-1"
                warehouse eq "WH-2"
            }
        }

        expr.findFilter<TenantIdFilter>()?.value.assert().isEqualTo("acme")
        expr.findFilter<EqualFilter>(warehouse)?.value.assert().isEqualTo("WH-1")
        expr.findFilter<EqualFilter> { it.value == "WH-2" }?.value.assert().isEqualTo("WH-2")
        expr.findFilter<InFilter>().assert().isNull()
        expr.findFilter<EqualFilter>(status).assert().isNull()
    }

    @Test
    fun `expectFilter should assert and return the single matching node`() {
        val expr = filter {
            tenantId("acme")
            status eq "OPEN"
            warehouse eq "WH-1"
        }

        val tenant = expr.expectFilter<TenantIdFilter> {
            value.assert().isEqualTo("acme")
        }
        tenant.value.assert().isEqualTo("acme")

        val statusFilter = expr.expectFilter<EqualFilter>(status) {
            value.assert().isEqualTo("OPEN")
        }
        statusFilter.value.assert().isEqualTo("OPEN")
    }

    @Test
    fun `expectFilter should fail when zero or multiple nodes match`() {
        val expr = filter {
            status eq "OPEN"
            warehouse eq "WH-1"
            warehouse eq "WH-2"
        }

        assertThrownBy<AssertionError> {
            expr.expectFilter<TenantIdFilter>()
        }.hasMessageContaining("Expected a TenantIdFilter").hasMessageContaining("none was found")

        assertThrownBy<AssertionError> {
            expr.expectFilter<EqualFilter>()
        }.hasMessageContaining("Expected one EqualFilter").hasMessageContaining("found 3")

        assertThrownBy<AssertionError> {
            expr.expectFilter<EqualFilter>(sku)
        }.hasMessageContaining("Expected a EqualFilter on field state.sku").hasMessageContaining("none was found")

        assertThrownBy<AssertionError> {
            expr.expectFilter<EqualFilter>(warehouse)
        }.hasMessageContaining("Expected one EqualFilter on field state.warehouseId").hasMessageContaining("found 2")
    }

    @Test
    fun `KClass overloads should work with default and explicit arguments`() {
        val expr = filter {
            tenantId("acme")
            status eq "OPEN"
            or {
                warehouse eq "WH-1"
                warehouse eq "WH-2"
            }
        }

        expr.findFilters(EqualFilter::class).map { it.value }.assert().containsExactly("OPEN", "WH-1", "WH-2")
        expr.findFilters(EqualFilter::class) { it.field == status }.map { it.value }.assert().containsExactly("OPEN")
        expr.findFilters(EqualFilter::class, warehouse).map { it.value }.assert().containsExactly("WH-1", "WH-2")

        expr.findFilter(TenantIdFilter::class)?.value.assert().isEqualTo("acme")
        expr.findFilter(InFilter::class).assert().isNull()
        expr.findFilter(EqualFilter::class) { it.value == "WH-2" }?.value.assert().isEqualTo("WH-2")
        expr.findFilter(EqualFilter::class, warehouse)?.value.assert().isEqualTo("WH-1")

        expr.expectFilter(TenantIdFilter::class).value.assert().isEqualTo("acme")
        expr.expectFilter(TenantIdFilter::class) {
            value.assert().isEqualTo("acme")
        }.value.assert().isEqualTo("acme")

        expr.expectFilter(EqualFilter::class, status).value.assert().isEqualTo("OPEN")
        expr.expectFilter(EqualFilter::class, status) {
            value.assert().isEqualTo("OPEN")
        }.value.assert().isEqualTo("OPEN")

        assertThrownBy<AssertionError> {
            expr.expectFilter(InFilter::class)
        }.hasMessageContaining("Expected a InFilter").hasMessageContaining("none was found")

        assertThrownBy<AssertionError> {
            expr.expectFilter(EqualFilter::class, warehouse)
        }.hasMessageContaining("Expected one EqualFilter on field state.warehouseId").hasMessageContaining("found 2")
    }
}
