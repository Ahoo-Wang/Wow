/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.example.java;

import me.ahoo.wow.api.annotation.OnEvent;
import me.ahoo.wow.api.annotation.Reactor;
import me.ahoo.wow.api.subscribe.StateTypedEvent;
import me.ahoo.wow.api.subscribe.SubscriptionContext;

/**
 * A Java {@link Reactor} reacting to committed {@link Deposited} events with its idempotency key.
 */
@Reactor
public class AccountActivityReactor {
    private final AccountActivityFeed feed;

    public AccountActivityReactor(AccountActivityFeed feed) {
        this.feed = feed;
    }

    @OnEvent
    public void onDeposited(StateTypedEvent<AccountState, Deposited> event, SubscriptionContext context) {
        feed.record(event.getRef().getId(), event.getState().getBalance(), context.getInvocationKey());
    }
}
