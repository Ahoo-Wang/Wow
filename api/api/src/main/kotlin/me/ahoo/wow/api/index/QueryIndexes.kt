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

package me.ahoo.wow.api.index

import me.ahoo.wow.api.annotation.ExperimentalWowApi

/**
 * The operator's actions on the query indexes a node manages (#8435). A build leaves the index it replaces in place,
 * since a node of an earlier version of the application may still read it; the operator drops what the calling node's
 * plan no longer names, once no such node runs, through the node's operator route.
 *
 * The action is authorized as a system command is, on the aggregate type whose indexes it drops, and is an operational
 * one: a node without an authorizer that decides operational commands refuses it to every caller.
 */
@ExperimentalWowApi
object QueryIndexes {
    /** The namespace of the query indexes' system actions. */
    const val NAMESPACE: String = "wow.query"

    /**
     * The drop of the managed query indexes of an aggregate type that the calling node's plan no longer names, once
     * every planned one stands: no command runs, the node drops them itself.
     */
    const val DROP_UNPLANNED: String = "$NAMESPACE.DropUnplannedIndexes"
}
