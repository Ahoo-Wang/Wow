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

package me.ahoo.wow.clickhouse

/**
 * What a query answers over one release's frozen ClickHouse tables, each row its compact JSON: literals of that
 * release, written by hand, never computed by today's writer. A later minor gets an entry of its own, and an entry of a
 * released one never changes.
 */
internal data class ClickHouseFrozenExpectations(
    /** `_state_events`: every column of the first commit. */
    val placedCommit: String,
    /** `_state_events`: the commit, its events' names and stored positions, and what its access attributes are of. */
    val commits: List<String>,
    /** `_events`: each event at its `event_index`. */
    val events: List<String>,
    /** `_state`: the row of each aggregate, with its replacing order. */
    val states: List<String>,
    /** `_state_flat`: every column of each aggregate. */
    val flatStates: List<String>,
    /** `wow_catalog`: whose each table is and how its rows are read. */
    val catalog: List<String>,
    /** `wow_catalog`: what `_state` holds that is sensitive, refers to an aggregate, or is an access attribute. */
    val stateCatalog: String,
) {
    companion object {
        fun of(release: String): ClickHouseFrozenExpectations = when (release) {
            "10.0.0" -> V10_0_0
            else -> error("No expectations of the frozen ClickHouse samples of $release: add them beside 10.0.0's.")
        }

        private const val ACCESS =
            """{\"owner\":\"owner-1\",\"space\":\"space-1\",\"region\":\"eu\",\"colors\":[\"blue\",\"red\"],""" +
                """\"rank\":4200000000,\"vip\":true}"""

        private val V10_0_0 = ClickHouseFrozenExpectations(
            placedCommit = """{"id":"shop.order/tenant-1/order-1@1","tenant_id":"tenant-1","aggregate_id":"order-1","version":1,""" +
                """"command_id":"command-1","request_id":"request-1","command_type":"shop.order.PlaceOrder",""" +
                """"commit_time":"2026-01-01 00:00:00.123","owner_id":"owner-1","space_id":"space-1","deleted":false,""" +
                """"access":"$ACCESS","correlation_id":"correlation-1","causation_id":"upstream@1",""" +
                """"headers":{"app_id":"console","X-Trace":"trace-1"},"operator_id":"alice",""" +
                """"operator_tenant_id":"tenant-0","operator_acted_elsewhere":true,"events":[""" +
                """{"name":"order_placed","revision":1,"body":"{\"total\":12.30,\"phone\":\"000-0000-0001\"}","index":0},""" +
                """{"name":"order_audited","revision":1,"body":"{\"ok\":true}","index":1},""" +
                """{"name":"order_noted","revision":2,"body":"{\"note\":\"fast\"}","index":2}],""" +
                """"state":"{\"status\":\"PLACED\",\"note\":null,\"buyerId\":\"buyer-1\",\"phone\":\"000-0000-0001\",""" +
                """\"quantity\":2,\"units\":9007199254740993,\"total\":12.30,\"discount\":null,\"rate\":0.5,""" +
                """\"paid\":false,\"version\":1,\"lines\":[{\"sku\":\"A-1\",\"price\":12.30}]}",""" +
                """"schema_fingerprint":"fingerprint-1","state_numbers":{"quantity":"2","units":"9007199254740993",""" +
                """"total":"12.30","rate":"0.5","version":"1"},"access_as_of":1,"access_as_of_epoch":0}""",
            commits = listOf(
                """{"id":"shop.order/tenant-1/order-1@1","commit_time":"2026-01-01 00:00:00.123","deleted":false,""" +
                    """"names":["order_placed","order_audited","order_noted"],"positions":[0,1,2],""" +
                    """"access_as_of":1,"access_as_of_epoch":0}""",
                """{"id":"shop.order/tenant-1/order-1@2","commit_time":"2026-01-01 00:00:01.123","deleted":false,""" +
                    """"names":["order_paid"],"positions":[0],"access_as_of":2,"access_as_of_epoch":1}""",
                """{"id":"shop.order/tenant-1/order-1@3","commit_time":"2026-01-01 00:00:02.123","deleted":false,""" +
                    """"names":["order_noted"],"positions":[2],"access_as_of":3,"access_as_of_epoch":2}""",
                """{"id":"shop.order/tenant-2/order-2@1","commit_time":"2026-02-01 00:00:00.000","deleted":true,""" +
                    """"names":["order_placed"],"positions":[0],"access_as_of":0,"access_as_of_epoch":0}""",
            ),
            events = listOf(
                """{"id":"shop.order/tenant-1/order-1@1","event_index":1,"event_name":"order_placed","event_revision":1,""" +
                    """"body":"{\"total\":12.30,\"phone\":\"000-0000-0001\"}","command_id":"command-1",""" +
                    """"causation_id":"upstream@1"}""",
                """{"id":"shop.order/tenant-1/order-1@1","event_index":2,"event_name":"order_audited","event_revision":1,""" +
                    """"body":"{\"ok\":true}","command_id":"command-1","causation_id":"upstream@1"}""",
                """{"id":"shop.order/tenant-1/order-1@1","event_index":3,"event_name":"order_noted","event_revision":2,""" +
                    """"body":"{\"note\":\"fast\"}","command_id":"command-1","causation_id":"upstream@1"}""",
                """{"id":"shop.order/tenant-1/order-1@2","event_index":1,"event_name":"order_paid","event_revision":1,""" +
                    """"body":"{\"total\":99.90}","command_id":"command-2",""" +
                    """"causation_id":"shop.order/tenant-1/order-1@1"}""",
                """{"id":"shop.order/tenant-1/order-1@3","event_index":3,"event_name":"order_noted","event_revision":2,""" +
                    """"body":"{\"note\":\"after\"}","command_id":"command-3","causation_id":""}""",
                """{"id":"shop.order/tenant-2/order-2@1","event_index":1,"event_name":"order_placed","event_revision":1,""" +
                    """"body":"{\"total\":0,\"phone\":\"\"}","command_id":"command-4","causation_id":""}""",
            ),
            states = listOf(
                """{"id":"shop.order/tenant-1/order-1@3","replacing_order":"55340232234013556738",""" +
                    """"schema_fingerprint":"fingerprint-1","access_as_of":3,"access_as_of_epoch":2}""",
                """{"id":"shop.order/tenant-2/order-2@1","replacing_order":"18446744073709551616",""" +
                    """"schema_fingerprint":"fingerprint-1","access_as_of":0,"access_as_of_epoch":0}""",
            ),
            flatStates = listOf(
                """{"id":"shop.order/tenant-1/order-1@3","tenant_id":"tenant-1","aggregate_id":"order-1","version":3,""" +
                    """"commit_time":"2026-01-01 00:00:02.123","owner_id":"owner-1","space_id":"space-1","deleted":false,""" +
                    """"access":"$ACCESS","access_owner":"owner-1","access_space":"space-1","access_region":"eu",""" +
                    """"access_colors":["blue","red"],"access_rank":"4200000000","access_vip":true,"status":"PAID",""" +
                    """"note":"after","buyerId":"buyer-1","phone":"000-0000-0001","quantity":"2",""" +
                    """"units":"9007199254740993","total":"99.9","discount":"1.5","rate":0.5,"paid":true,""" +
                    """"state_version":"3"}""",
                """{"id":"shop.order/tenant-2/order-2@1","tenant_id":"tenant-2","aggregate_id":"order-2","version":1,""" +
                    """"commit_time":"2026-02-01 00:00:00.000","owner_id":"","space_id":"","deleted":true,"access":"",""" +
                    """"access_owner":null,"access_space":null,"access_region":null,"access_colors":[],"access_rank":null,""" +
                    """"access_vip":null,"status":"PLACED","note":null,"buyerId":"buyer-2","phone":"","quantity":"0",""" +
                    """"units":"0","total":"0","discount":null,"rate":0,"paid":false,"state_version":"1"}""",
            ),
            catalog = listOf(
                """{"table":"shop__order__events","role":"events","access_columns":[],"revisions":["order_noted:2","order_placed:1"],""" +
                    """"declared":["body.command","body.note","body.phone","body.total"]}""",
                """{"table":"shop__order__state","role":"state",""" +
                    """"access_columns":["owner:string:false","space:string:false","region:string:false",""" +
                    """"colors:string:true","rank:integer:false","vip:boolean:false"],"revisions":["order_noted:2","order_placed:1"],""" +
                    """"declared":["state.buyerId","state.discount","state.lines","state.lines.price","state.lines.sku",""" +
                    """"state.note","state.paid","state.phone","state.quantity","state.rate","state.status","state.total",""" +
                    """"state.units","state.version"]}""",
                """{"table":"shop__order__state_events","role":"state_events","access_columns":[],""" +
                    """"revisions":["order_noted:2","order_placed:1"],"declared":["events.body.command","events.body.note",""" +
                    """"events.body.phone","events.body.total","state.buyerId","state.discount","state.lines",""" +
                    """"state.lines.price","state.lines.sku","state.note","state.paid","state.phone","state.quantity",""" +
                    """"state.rate","state.status","state.total","state.units","state.version"]}""",
                """{"table":"shop__order__state_flat","role":"state_flat",""" +
                    """"access_columns":["owner:string:false","space:string:false","region:string:false",""" +
                    """"colors:string:true","rank:integer:false","vip:boolean:false"],"revisions":["order_noted:2","order_placed:1"],""" +
                    """"declared":[]}""",
            ),
            stateCatalog = """{"format":1,"service":"shop-service","context":"shop","aggregate":"order","ownership":"owner",""" +
                """"tenant_column":"tenant_id","owner_column":"owner_id","space_column":"space_id","sensitive":[""" +
                """{"path":"phone","level":"display","mask":"{\"keepPrefix\":3,\"keepSuffix\":4}","event":"","revision":0},""" +
                """{"path":"state.phone","level":"display","mask":"{\"keepPrefix\":3,\"keepSuffix\":4}","event":"","revision":0},""" +
                """{"path":"state_numbers","level":"display","mask":"","event":"","revision":0}],""" +
                """"references":[{"path":"buyerId","context":"crm","aggregate":"buyer"},""" +
                """{"path":"state.buyerId","context":"crm","aggregate":"buyer"}],""" +
                """"access":"policy","access_policy_mode":"declarative",""" +
                """"access_policy_digest":"7c26420824d890c005588f5da47d96afc775e36ff0bff936bc6fb322f118181a",""" +
                """"access_policy_rule":"{\"rules\":[{\"role\":\"auditor\",\"type\":\"has-role\"},""" +
                """{\"attribute\":\"region\",\"operator\":\"equal\",\"type\":\"comparison\",""" +
                """\"value\":{\"name\":\"region\",\"type\":\"caller-claim\"},\"valueType\":\"string\"}],\"type\":\"any-of\"}"}""",
        )
    }
}
