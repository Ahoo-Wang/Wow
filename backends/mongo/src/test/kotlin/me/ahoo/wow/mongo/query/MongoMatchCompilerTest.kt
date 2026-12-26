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

package me.ahoo.wow.mongo.query

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.AggregateIdsFilter
import me.ahoo.wow.api.query.AggregationExpression
import me.ahoo.wow.api.query.AggregationExpressionOperator
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.BetweenFilter
import me.ahoo.wow.api.query.ComparisonOperator
import me.ahoo.wow.api.query.ContainsAllFilter
import me.ahoo.wow.api.query.ContainsFilter
import me.ahoo.wow.api.query.DeletionFilter
import me.ahoo.wow.api.query.DeletionState
import me.ahoo.wow.api.query.ElementMatchFilter
import me.ahoo.wow.api.query.EndsWithFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.ExpressionFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.GreaterThanFilter
import me.ahoo.wow.api.query.IdFilter
import me.ahoo.wow.api.query.InFilter
import me.ahoo.wow.api.query.IsEmptyFilter
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.LessThanOrEqualFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotEqualFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.NotInFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.OwnerIdFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SearchFilter
import me.ahoo.wow.api.query.SearchMode
import me.ahoo.wow.api.query.SpaceIdFilter
import me.ahoo.wow.api.query.StartsWithFilter
import me.ahoo.wow.api.query.StringComparison
import me.ahoo.wow.api.query.TenantIdFilter
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.error.QueryExecutionException
import me.ahoo.wow.query.error.QueryRequestException
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaValidationException
import me.ahoo.wow.query.schema.QueryViolation
import org.bson.BsonDocument
import org.bson.BsonValue
import org.bson.Document
import org.bson.conversions.Bson
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class MongoMatchCompilerTest {
    private val schema = MongoQueryTestSchemas.SCHEMA

    private fun compile(filter: FilterExpression, schema: QueryModelSchema = this.schema): BsonDocument {
        val admitted = QueryAdmission.Trusted.list(ListQuery(filter), schema)
        return MongoMatchCompiler.compile(admitted.query.filter, admitted).toBsonDocument()
    }

    private fun json(filter: FilterExpression): String = compile(filter).toJson()

    @Test
    fun `system filters read the stored field names`() {
        json(TenantIdFilter("t")).assert().isEqualTo("""{"tenant_id": "t"}""")
        json(OwnerIdFilter("o")).assert().isEqualTo("""{"owner_id": "o"}""")
        json(SpaceIdFilter("s")).assert().isEqualTo("""{"space_id": "s"}""")
        json(IdFilter("a")).assert().isEqualTo("""{"aggregate_id": "a"}""")
        json(AggregateIdsFilter(listOf("a", "b"))).assert().isEqualTo("""{"aggregate_id": {"${'$'}in": ["a", "b"]}}""")
        json(DeletionFilter(DeletionState.ACTIVE)).assert().isEqualTo("""{"deleted": false}""")
        json(DeletionFilter(DeletionState.DELETED)).assert().isEqualTo("""{"deleted": true}""")
        json(DeletionFilter(DeletionState.ALL)).assert().isEqualTo("{}")
        json(EqualFilter(QueryField("firstEventTime"), 1)).assert().isEqualTo("""{"first_event_time": 1}""")
        json(GreaterThanFilter(QueryField("lastEventTime"), 1)).assert()
            .isEqualTo("""{"last_event_time": {"${'$'}gt": 1}}""")
        json(EqualFilter(QueryField("access.region"), "east")).assert().isEqualTo("""{"access.region": "east"}""")
        json(MatchAllFilter).assert().isEqualTo("{}")
        json(MatchNoneFilter).assert().isEqualTo("""{"_id": {"${'$'}in": []}}""")
    }

    @Test
    fun `field operators compile to their MongoDB match`() {
        val name = QueryField("state.name")
        val quantity = QueryField("state.quantity")
        json(NotEqualFilter(name, "a")).assert().isEqualTo("""{"state.name": {"${'$'}ne": "a"}}""")
        json(InFilter(quantity, listOf(1, 2))).assert().isEqualTo("""{"state.quantity": {"${'$'}in": [1, 2]}}""")
        json(NotInFilter(quantity, listOf(1))).assert().isEqualTo("""{"state.quantity": {"${'$'}nin": [1]}}""")
        json(BetweenFilter(quantity, 1, 3)).assert()
            .isEqualTo(
                """{"${'$'}and": [{"state.quantity": {"${'$'}gte": 1}}, {"state.quantity": {"${'$'}lte": 3}}]}"""
            )
        json(LessThanOrEqualFilter(quantity, 1)).assert().isEqualTo("""{"state.quantity": {"${'$'}lte": 1}}""")
        json(ContainsAllFilter(QueryField("state.keywords"), listOf("a", "b"))).assert()
            .isEqualTo("""{"state.keywords": {"${'$'}all": ["a", "b"]}}""")
        json(
            IsEmptyFilter(QueryField("state.keywords"))
        ).assert().isEqualTo("""{"state.keywords": {"${'$'}size": 0}}""")
        json(IsNullFilter(name)).assert().isEqualTo("""{"state.name": null}""")
        json(IsNotNullFilter(name)).assert().isEqualTo("""{"state.name": {"${'$'}ne": null}}""")
        json(ExistsFilter(name)).assert().isEqualTo("""{"state.name": {"${'$'}exists": true}}""")
        json(NotExistsFilter(name)).assert().isEqualTo("""{"state.name": {"${'$'}exists": false}}""")
        json(OrFilter(listOf(EqualFilter(name, "a"), EqualFilter(name, "b")))).assert()
            .isEqualTo("""{"${'$'}or": [{"state.name": "a"}, {"state.name": "b"}]}""")
        json(NorFilter(listOf(EqualFilter(name, "a")))).assert().isEqualTo("""{"${'$'}nor": [{"state.name": "a"}]}""")
        json(AndFilter(listOf(TenantIdFilter("t"), EqualFilter(name, "a")))).assert()
            .isEqualTo("""{"${'$'}and": [{"tenant_id": "t"}, {"state.name": "a"}]}""")
    }

    @Test
    fun `presence asks about the value, not an array's elements, where a field may hold a null element`() {
        // #7321: MongoDB's null equality matches an array through a null element; such an array is present, not null.
        val keywords = QueryField("state.keywords")
        json(IsNullFilter(keywords)).assert().isEqualTo(
            """{"${'$'}and": [{"state.keywords": null}, {"state.keywords": {"${'$'}not": {"${'$'}type": 4}}}]}""",
        )
        json(IsNotNullFilter(keywords)).assert().isEqualTo(
            """{"${'$'}or": [{"state.keywords": {"${'$'}ne": null}}, {"state.keywords": {"${'$'}type": 4}}]}""",
        )
        // A field declared no array keeps the one comparison; one in an array of objects is read in its element.
        val lines = QueryField("state.lines")
        json(ElementMatchFilter(lines, IsNullFilter(QueryField("sku")))).assert()
            .contains(""""state.lines": {"${'$'}elemMatch": {"sku": null}}""", """{"state.lines.sku": null}""")
        json(ElementMatchFilter(lines, IsNotNullFilter(QueryField("sku")))).assert()
            .contains(""""state.lines": {"${'$'}elemMatch": {"sku": {"${'$'}ne": null}}}""")
    }

    @Test
    fun `a range over an array asks one element for both its bounds, and a value that is no array itself`() {
        val lines = QueryField("state.lines")
        val scores = """{"state.scores": {"${'$'}gte": 3}}, {"state.scores": {"${'$'}lte": 6}}"""
        json(BetweenFilter(QueryField("state.scores"), 3, 6)).assert().isEqualTo(
            """{"${'$'}and": [$scores, {"${'$'}or": [{"state.scores": {"${'$'}elemMatch": """ +
                """{"${'$'}gte": 3, "${'$'}lte": 6}}}, {"state.scores": {"${'$'}not": {"${'$'}type": 4}}}]}]}""",
        )
        // A field of one value, in an element too, keeps the two comparisons.
        json(ElementMatchFilter(lines, BetweenFilter(QueryField("quantity"), 3, 6))).assert()
            .contains(""""state.lines": {"${'$'}elemMatch": {"${'$'}and": [{"quantity": {"${'$'}gte": 3}}, """)
            .doesNotContain(""""${'$'}elemMatch": {"${'$'}gte"""")
    }

    @Test
    fun `a decimal operand is the Decimal128 of its digits, an integer stays one`() {
        val amount = QueryField("state.amount")
        json(EqualFilter(amount, 0.1)).assert().isEqualTo("""{"state.amount": {"${'$'}numberDecimal": "0.1"}}""")
        json(EqualFilter(amount, BigDecimal("0.100"))).assert()
            .isEqualTo("""{"state.amount": {"${'$'}numberDecimal": "0.100"}}""")
        json(GreaterThanFilter(amount, 2)).assert().isEqualTo("""{"state.amount": {"${'$'}gt": 2}}""")
        json(InFilter(amount, listOf(1.5, 2L))).assert()
            .isEqualTo("""{"state.amount": {"${'$'}in": [{"${'$'}numberDecimal": "1.5"}, 2]}}""")
        MongoMatchCompiler.stored(java.math.BigInteger.TWO.pow(70)).toString().assert()
            .isEqualTo("1180591620717411303424")
        MongoMatchCompiler.stored(java.math.BigInteger.TEN).assert().isEqualTo(10L)
        MongoMatchCompiler.stored(1.5f).toString().assert().isEqualTo("1.5")
        violation { compile(EqualFilter(amount, BigDecimal("1." + "1".repeat(40)))) }
            .assert().isEqualTo(QueryViolation.StorageUnsupported("numeric operands beyond 34 significant digits"))
    }

    @Test
    fun `string matches escape every regex metacharacter`() {
        val name = QueryField("state.name")
        json(ContainsFilter(name, ".*(a|b)[c]{2}^$\\+?")).assert().isEqualTo(
            """{"state.name": {"${'$'}regularExpression": {"pattern": "\\.\\*\\(a\\|b\\)\\[c\\]\\{2\\}\\^\\${'$'}\\\\\\+\\?", "options": ""}}}""",
        )
        // Ignoring case, each letter the class of the characters it folds with, matched without the `i` option.
        json(StartsWithFilter(name, "aſ", StringComparison.CASE_INSENSITIVE)).assert()
            .isEqualTo("""{"state.name": {"${'$'}regularExpression": {"pattern": "^[Aa][Ssſ]", "options": ""}}}""")
        // `\z`, not `$`, which would also match before a trailing newline (finding R2.2-4).
        json(EndsWithFilter(name, "a")).assert()
            .isEqualTo("""{"state.name": {"${'$'}regularExpression": {"pattern": "a\\z", "options": ""}}}""")
    }

    @Test
    fun `a regular expression past MongoDB's 32,764 bytes should be refused before any request`() {
        val name = QueryField("state.name")
        // 8,191 letters of four bytes each ([Aa]) make 32,764, the bound itself; a case-sensitive operand is its bytes.
        compile(ContainsFilter(name, "a".repeat(8_191), StringComparison.CASE_INSENSITIVE))
        compile(ContainsFilter(name, "é".repeat(16_382)))
        violation { compile(ContainsFilter(name, "a".repeat(8_192), StringComparison.CASE_INSENSITIVE)) }
            .assert().isEqualTo(
                QueryViolation.StorageUnsupported(
                    "a match of a 8192-character operand, whose regular expression of 32768 bytes passes the 32764 " +
                        "MongoDB holds",
                    name,
                ),
            )
        violation { compile(EndsWithFilter(name, "é".repeat(16_382))) }
            .assert().isInstanceOf(QueryViolation.StorageUnsupported::class.java)
    }

    @Test
    fun `an element match also reads a single object where the array is`() {
        val lines = QueryField("state.lines")
        json(ElementMatchFilter(lines, EqualFilter(QueryField("sku"), "A"))).assert().isEqualTo(
            """{"${'$'}or": [{"state.lines": {"${'$'}elemMatch": {"sku": "A"}}}, """ +
                """{"${'$'}and": [{"state.lines": {"${'$'}type": 3}}, {"state.lines": {"${'$'}not": {"${'$'}type": 4}}}, """ +
                """{"state.lines.sku": "A"}]}]}""",
        )
        val nested = json(
            ElementMatchFilter(lines, ElementMatchFilter(QueryField("parts"), EqualFilter(QueryField("name"), "nut"))),
        )
        // Inside the element the paths are relative; inside a single object they continue its path.
        nested.assert().contains(""""parts": {"${'$'}elemMatch": {"name": "nut"}}""")
        nested.assert().contains(""""parts.name": "nut"""")
        nested.assert().contains(""""state.lines.parts": {"${'$'}elemMatch": {"name": "nut"}}""")
        nested.assert().contains(""""state.lines.parts.name": "nut"""")
    }

    @Test
    fun `an expression compares a computed value that exists`() {
        val expression = AggregationExpression.Binary(
            AggregationExpressionOperator.MULTIPLY,
            AggregationExpression.Field(QueryField("state.amount")),
            AggregationExpression.Constant(2.0),
        )
        val compiled = json(ExpressionFilter(expression, ComparisonOperator.GTE, 10.0))
        compiled.assert().startsWith("""{"${'$'}expr": {"${'$'}let": {"vars": {"value": """)
        compiled.assert().contains(""""${'$'}gte": ["${'$'}${'$'}value", 10.0]""")
        compiled.assert().contains(""""${'$'}state.amount"""")
    }

    @Test
    fun `operands never become operators or code`() {
        val name = QueryField("state.name")
        val hostile = listOf(
            "\$where",
            "\$function",
            "this.a == 1 || true",
            "'; return true; var x='",
            """{"${'$'}gt": ""}""",
            "\$\$ROOT",
            "\u0000",
        )
        val filters = hostile.flatMap { value ->
            listOf(
                EqualFilter(name, value),
                NotEqualFilter(name, value),
                InFilter(name, listOf(value)),
                GreaterThanFilter(name, value),
                ContainsFilter(name, value),
                StartsWithFilter(name, value, StringComparison.CASE_INSENSITIVE),
                EqualFilter(QueryField("access.region"), value),
                ElementMatchFilter(QueryField("state.lines"), EqualFilter(QueryField("sku"), value)),
            )
        }
        filters.forEach { filter ->
            val compiled = compile(filter)
            operators(compiled).filter { it in CODE_OPERATORS }.assert().describedAs("$filter").isEmpty()
            // Every value stays a value: no key of the match is an operand.
            keys(compiled).none { key -> hostile.any { key == it } }.assert().describedAs("$filter").isTrue()
        }
    }

    @Test
    fun `a path MongoDB cannot address never reaches a document`() {
        listOf("\$where", "state.\$gt", "state..name", "", "state.", "a\u0000b", "\$").forEach { path ->
            assertThrownBy<QueryExecutionException> { MongoSnapshotDocuments.checked(path) }
        }
        MongoSnapshotDocuments.checked("state.lines.sku").assert().isEqualTo("state.lines.sku")
        MongoSnapshotDocuments.checked("access.@type").assert().isEqualTo("access.@type")
    }

    @Test
    fun `full-text search runs once, outside NOR, and a phrase has no quotes`() {
        val text = MongoQueryTestSchemas.schema(
            MongoQueryTestSchemas.adapter(
                indexes = listOf(Document("name", "text").append("key", Document("state.name", "text")))
            ),
        )
        compile(SearchFilter("wow"), text).toJson().assert()
            .isEqualTo("""{"${'$'}text": {"${'$'}search": "wow"}}""")
        // #7591: a leading minus and quotes are plain terms, never $text's negation or phrase.
        compile(SearchFilter("a -b \"c d\""), text).toJson().assert()
            .isEqualTo("""{"${'$'}text": {"${'$'}search": "a  b  c d "}}""")
        compile(SearchFilter("wow now", mode = SearchMode.PHRASE), text).toJson().assert()
            .isEqualTo("""{"${'$'}text": {"${'$'}search": "\"wow now\""}}""")
        violation { compile(SearchFilter("say \"wow\"", mode = SearchMode.PHRASE), text) }.assert()
            .isEqualTo(QueryViolation.StorageUnsupported("double quotes in a PHRASE search query"))
        val twice = QueryViolation.StorageUnsupported(
            "more than one search filter, or a search filter beneath OR or NOR",
        )
        violation { compile(AndFilter(listOf(SearchFilter("a"), SearchFilter("b"))), text) }.assert().isEqualTo(twice)
        violation { compile(NorFilter(listOf(SearchFilter("a"))), text) }.assert().isEqualTo(twice)
        // An OR of a search and an equality, which the server cannot plan (#7592), even inside an AND.
        val disjunction = OrFilter(listOf(SearchFilter("a"), EqualFilter(QueryField("state.name"), "b")))
        violation { compile(disjunction, text) }.assert().isEqualTo(twice)
        violation { compile(AndFilter(listOf(disjunction, EqualFilter(QueryField("state.name"), "c"))), text) }
            .assert().isEqualTo(twice)
    }

    @Test
    fun `declared access null pair reads access_null on snapshots when enabled, and falls back otherwise`() {
        val region = QueryField("access.region")
        val pair = AndFilter(listOf(ExistsFilter(region), IsNullFilter(region)))
        val admitted = QueryAdmission.Trusted.list(ListQuery(pair), schema)
        MongoMatchCompiler.compile(admitted.query.filter, admitted, useNullMarker = true).toBsonDocument().toJson()
            .assert().isEqualTo("""{"${'$'}and": [{"access_null": "region"}]}""")
        MongoMatchCompiler.compile(admitted.query.filter, admitted, useNullMarker = false).toBsonDocument().toJson()
            .assert().isEqualTo(
                """{"${'$'}and": [{"access.region": {"${'$'}exists": true}}, {"access.region": null}]}"""
            )
        // Scoped compilation (element scopes / metric filters) never reads the array `access_null` marker.
        MongoMatchCompiler.compileScoped(admitted.query.filter, admitted).toBsonDocument().toJson()
            .assert().isEqualTo(
                """{"${'$'}and": [{"access.region": {"${'$'}exists": true}}, {"access.region": null}]}"""
            )
    }

    private fun declaredEventsSchema(): QueryModelSchema {
        val type = AggregateType("shop", "order")
        val manifest = Manifest(
            contexts = listOf(
                ContextManifest(
                    "shop",
                    aggregates = listOf(
                        AggregateManifest(
                            "order",
                            state = StateManifest(Manifest.schemaRef("shop.OrderState")),
                            access = listOf(
                                AccessAttributeManifest("region", AccessAttributeManifest.Type.STRING),
                                AccessAttributeManifest("tier", AccessAttributeManifest.Type.INTEGER),
                                AccessAttributeManifest("active", AccessAttributeManifest.Type.BOOLEAN),
                                AccessAttributeManifest("teams", AccessAttributeManifest.Type.STRING, multiple = true),
                                AccessAttributeManifest(
                                    "levels",
                                    AccessAttributeManifest.Type.INTEGER,
                                    multiple = true
                                ),
                            ),
                        ),
                    ),
                ),
            ),
            defs = mapOf("shop.OrderState" to mapOf("type" to "object")),
        )
        return runBlocking {
            QueryModelCompiler.of(events = EventsQuerySchemas(manifest))
                .compile(QuerySchemaContext(QueryModelRef.Events(type)), MongoEventStorageAdapter)
                .schema()
        }
    }

    @Test
    fun `events queries compile declared and built-in access filters to tenant-scoped access_key (#8919)`() {
        val eventsSchema = declaredEventsSchema()
        fun eventsJson(filter: FilterExpression, tenants: List<String>? = listOf("t1")): String {
            val tenantFilter = tenants?.map(::TenantIdFilter)?.let { it.singleOrNull() ?: OrFilter(it) }
            return compile(AndFilter(listOfNotNull(tenantFilter, filter)), eventsSchema).toJson()
        }

        val region = QueryField("access.region")
        val tier = QueryField("access.tier")
        val active = QueryField("access.active")
        val teams = QueryField("access.teams")

        // Equal / In over String, Long/Int, Boolean compile to access_key.<attr>
        eventsJson(EqualFilter(region, "eu")).assert().contains(""""access_key.region": "2:t1eu"""")
        eventsJson(EqualFilter(tier, 3)).assert().contains(""""access_key.tier": "L2:t13"""")
        eventsJson(EqualFilter(active, true)).assert().contains(""""access_key.active": "B2:t1true"""")
        eventsJson(InFilter(region, listOf("eu", "us"))).assert()
            .contains(""""access_key.region": {"${'$'}in": ["2:t1eu", "2:t1us"]}""")
        eventsJson(EqualFilter(region, "eu"), tenants = listOf("t1", "t2")).assert()
            .contains(""""access_key.region": {"${'$'}in": ["2:t1eu", "2:t2eu"]}""")

        // ContainsAllFilter: single value delegates to eq/$in, multiple values use $all (per-tenant OR for multi-tenant)
        eventsJson(ContainsAllFilter(teams, listOf("vip"))).assert().contains(""""access_key.teams": "2:t1vip"""")
        eventsJson(ContainsAllFilter(teams, listOf("vip", "gold"))).assert()
            .contains(""""access_key.teams": {"${'$'}all": ["2:t1vip", "2:t1gold"]}""")
        eventsJson(ContainsAllFilter(teams, listOf("vip", "gold")), tenants = listOf("t1", "t2")).assert()
            .contains(
                """"${'$'}or": [{"access_key.teams": {"${'$'}all": ["2:t1vip", "2:t1gold"]}}, """ +
                    """{"access_key.teams": {"${'$'}all": ["2:t2vip", "2:t2gold"]}}]""",
            )

        // StartsWithFilter compiles to rooted tenant-prefixed regex on access_key.<attr> (escapes tenant regex chars)
        eventsJson(StartsWithFilter(region, "eu-"), tenants = listOf("t.1")).assert()
            .contains(""""access_key.region": {"${'$'}regularExpression": {"pattern": "^3:t\\.1eu-", "options": ""}}""")
        eventsJson(StartsWithFilter(region, "a", StringComparison.CASE_INSENSITIVE)).assert()
            .contains(""""access_key.region": {"${'$'}regularExpression": {"pattern": "^2:t1[Aa]", "options": ""}}""")
        eventsJson(StartsWithFilter(region, "eu"), tenants = listOf("t1", "t2")).assert()
            .contains(""""${'$'}or": [{"access_key.region": {"${'$'}regularExpression": {"pattern": "^2:t1eu"""")
    }

    @Test
    fun `events access filters fall back to access field for null, empty, wildcard tenant, and snapshot queries (#8919)`() {
        val eventsSchema = declaredEventsSchema()
        fun eventsJson(filter: FilterExpression, tenants: List<String>? = listOf("t1")): String {
            val tenantFilter = tenants?.map(::TenantIdFilter)?.let { it.singleOrNull() ?: OrFilter(it) }
            return compile(AndFilter(listOfNotNull(tenantFilter, filter)), eventsSchema).toJson()
        }

        val region = QueryField("access.region")
        val teams = QueryField("access.teams")

        // Unsupported operands (BigInteger beyond Long) fall back to access.<attr>.
        val huge = java.math.BigInteger.TWO.pow(70)
        eventsJson(EqualFilter(QueryField("access.tier"), huge)).assert()
            .contains(""""access.tier": {"${'$'}numberDecimal": "1180591620717411303424"}""")
            .doesNotContain("access_key")
        eventsJson(ContainsAllFilter(QueryField("access.levels"), listOf(1L, huge))).assert()
            .contains(""""access.levels": {"${'$'}all": [1, {"${'$'}numberDecimal": "1180591620717411303424"}]}""")
        // Non-access events fields and element-scoped predicates never rewrite to access_key.
        eventsJson(EqualFilter(QueryField("commandType"), "shop.order.Pay")).assert()
            .contains(""""command_type": "shop.order.Pay"""").doesNotContain("access_key")
        eventsJson(StartsWithFilter(QueryField("commandType"), "shop.")).assert()
            .contains(""""command_type": {"${'$'}regularExpression"""").doesNotContain("access_key")
        eventsJson(ElementMatchFilter(QueryField("events"), EqualFilter(QueryField("name"), "Paid"))).assert()
            .contains(""""events": {"${'$'}elemMatch": {"name": "Paid"}}""").doesNotContain("access_key")

        // Contradictory required tenants (t1 AND t2 -> empty set): eq/$in -> empty $in, multi-$all & startsWith -> MATCH_NONE,
        // and non-keyable operand (huge BigInteger) still falls back to access.<attr>.
        val contradictory = AndFilter(listOf(TenantIdFilter("t1"), TenantIdFilter("t2")))
        compile(AndFilter(listOf(contradictory, EqualFilter(region, "eu"))), eventsSchema).toJson().assert()
            .contains(""""access_key.region": {"${'$'}in": []}""")
        compile(AndFilter(listOf(contradictory, EqualFilter(QueryField("access.tier"), huge))), eventsSchema)
            .toJson().assert().contains(""""access.tier": {"${'$'}numberDecimal": "1180591620717411303424"}""")
        compile(AndFilter(listOf(contradictory, ContainsAllFilter(teams, listOf("vip", "gold")))), eventsSchema)
            .toJson().assert().contains(""""_id": {"${'$'}in": []}""")
        compile(AndFilter(listOf(contradictory, StartsWithFilter(region, "eu"))), eventsSchema).toJson().assert()
            .contains(""""_id": {"${'$'}in": []}""")

        // tenant=* (no required tenant), IS_NULL (EXISTS+IS_NULL), IS_EMPTY stay on access.<attr>.
        eventsJson(EqualFilter(region, "eu"), tenants = null).assert()
            .contains(""""access.region": "eu"""").doesNotContain("access_key")
        eventsJson(StartsWithFilter(region, "eu"), tenants = null).assert()
            .contains(""""access.region": {"${'$'}regularExpression"""").doesNotContain("access_key")
        eventsJson(ContainsAllFilter(teams, listOf("vip", "gold")), tenants = null).assert()
            .contains(""""access.teams": {"${'$'}all": ["vip", "gold"]}""").doesNotContain("access_key")
        eventsJson(AndFilter(listOf(ExistsFilter(region), IsNullFilter(region)))).assert()
            .contains(""""access.region": {"${'$'}exists": true}""", """"access.region": null""")
            .doesNotContain("access_key")
        eventsJson(IsEmptyFilter(teams)).assert()
            .contains(""""access.teams": {"${'$'}size": 0}""").doesNotContain("access_key")
        // Snapshot model never rewrites access.<attr> to access_key.<attr>.
        json(AndFilter(listOf(TenantIdFilter("t1"), EqualFilter(region, "eu")))).assert()
            .contains(""""access.region": "eu"""").doesNotContain("access_key")
    }

    private fun violation(block: () -> Unit): QueryViolation = when (val error = runCatching(block).exceptionOrNull()) {
        is QueryRequestException -> checkNotNull(error.violation)
        is QuerySchemaValidationException -> checkNotNull(error.violation)
        else -> throw AssertionError("Expected a query violation, not $error.")
    }

    companion object {
        /** The operators that run code on the server; no compiled filter or pipeline may hold one. */
        val CODE_OPERATORS = setOf("\$where", "\$function", "\$accumulator")

        /** Every key of [value] and its descendants that names an operator. */
        fun operators(value: BsonValue): List<String> = keys(value).filter { it.startsWith("$") }

        fun keys(value: BsonValue): List<String> = when {
            value.isDocument -> value.asDocument().flatMap { (key, child) -> listOf(key) + keys(child) }
            value.isArray -> value.asArray().flatMap(::keys)
            else -> emptyList()
        }

        fun keys(pipeline: List<Bson>): List<String> = pipeline.flatMap { keys(it.toBsonDocument()) }
    }
}
