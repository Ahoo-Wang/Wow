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
import me.ahoo.wow.api.annotation.Saga;
import me.ahoo.wow.api.client.CommandRequest;
import me.ahoo.wow.api.subscribe.StateTypedEvent;

/**
 * A Java {@link Saga} that derives a welcome {@link Deposit} command whenever a new account opens.
 */
@Saga
public class AccountWelcomeSaga {
    public static final long WELCOME_BONUS = 10L;

    @OnEvent
    public CommandRequest<Deposit> onAccountOpened(StateTypedEvent<AccountState, AccountOpened> event) {
        return CommandRequest.builder(new Deposit(WELCOME_BONUS))
            .aggregateId(event.getRef().getId())
            .build();
    }
}
