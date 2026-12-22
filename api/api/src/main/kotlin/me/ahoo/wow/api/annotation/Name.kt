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

package me.ahoo.wow.api.annotation

/**
 * The name of an aggregate, a processor, a command, an event or a class they hold, in place of the one derived
 * from the class's simple name: a letter followed by letters, digits, `_` and `-` (`[A-Za-z][A-Za-z0-9_-]*`).
 * Commands and events are typed `context.aggregate.Name`.
 *
 * That form is the one rule of every name of a model, a handler's too, whether this annotation writes it or the
 * class's or the function's own name gives it: a name is a segment of a topic, of a route and of a `Wow-Wait` hop, and
 * the generated contracts take an identifier from it. The compiler refuses any other at its declaration; a class
 * whose own name gives none (`` `1st thing` ``) takes one with this annotation. An aggregate's name is also a part of
 * the names of its storage, lower-cased with `-` read as `_`, so it holds no two of `_` and `-` in a row, and no two
 * aggregates of a context fold to one (`Order-Item`, `order_item`).
 *
 * On a subscription handler (an [OnEvent], [OnRejected], [OnCommitted] or [OnSchedule] function), it is the handler's
 * name in its subscription, `processor.name`, in place of the function's: the subscription, its checkpoint and its
 * executions keep that name, so renaming the function with `@Name("<its former name>")` keeps the subscription.
 *
 * On any other class a state, a command, an event or a service route holds (a value, an enumeration, a subtype), it is
 * the class's name among the Manifest's schemas, `context.Name`, and so in the documents and the clients generated from
 * them, in place of its simple name after the name of the class that encloses it (`context.Payment.Card`); a class it
 * encloses is named after it. The build refuses two such classes of one name in a context: this names one apart, and
 * the build holds it to the same form when it writes the schemas. The JSON says nothing of it: a subtype's type id stays
 * the one Jackson's annotations give.
 *
 * A parameter's dependency is named by [DependencyName], not by this.
 *
 * @param value the name: a letter followed by letters, digits, `_` and `-`; never a dot, which joins the names.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@MustBeDocumented
annotation class Name(
    val value: String,
)
