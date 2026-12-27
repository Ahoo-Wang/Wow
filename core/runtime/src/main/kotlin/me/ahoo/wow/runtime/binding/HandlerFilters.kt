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

package me.ahoo.wow.runtime.binding

import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.runtime.subscription.SubscriptionFilter

/**
 * The filter of a handler of [models] in [context]: their aggregates, and for a handler of each event of [eventType]
 * the names [models] store those events under, current and former, of the type itself or any subtype (a sealed
 * parent, an interface). A commit holding none of them completes at admission, before its events are decoded and its
 * state read, as the handler's own check would have skipped it; its checkpoint moves and a wait on it at this hop is
 * answered as for any entry a filter leaves out. A name [models] do not know is still handed on
 * ([SubscriptionFilter.known]), as decoding alone can say whether it is one of the type's. With no [eventType], or none
 * of [models]' events of it (a handler [SubscriptionBindings] refuses), the filter names no event: every commit is handed
 * on, as before.
 */
internal fun handlerFilter(
    context: String,
    models: List<AggregateModel<*>>,
    eventType: Class<*>?,
    ids: Set<String> = emptySet(),
): SubscriptionFilter = handlerFilter(context, models, listOfNotNull(eventType), ids)

internal fun handlerFilter(
    context: String,
    models: List<AggregateModel<*>>,
    eventTypes: Collection<Class<*>>,
    ids: Set<String> = emptySet(),
): SubscriptionFilter {
    val aggregates = models.mapTo(LinkedHashSet()) { it.type.name }
    val events = eventTypes.flatMapTo(LinkedHashSet()) { type ->
        models.flatMap { it.eventNamesOf(type) }
    }
    if (events.isEmpty()) {
        return SubscriptionFilter(context, aggregates, ids = ids)
    }
    val known = models.flatMapTo(LinkedHashSet()) { it.knownEventNames }
    return SubscriptionFilter(context, aggregates, events, ids, known)
}
