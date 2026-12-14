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

import me.ahoo.wow.api.annotation.AggregateRoot;
import me.ahoo.wow.api.annotation.OnCommand;
import me.ahoo.wow.api.decide.DecideScope;
import me.ahoo.wow.api.decide.Decision;

/**
 * A second Java aggregate exercising non-suspending {@link DecideScope} calls ({@code getNow}, {@code putResult}),
 * multi-event {@link Decision#events(Object...)}, {@link Decision.NoOp#INSTANCE}, and {@link Decision#reject}.
 */
@AggregateRoot
public class Wallet {
    private final WalletState state;

    public Wallet(WalletState state) {
        this.state = state;
    }

    public WalletOpened onCommand(OpenWallet command, DecideScope scope) {
        long now = scope.getNow();
        scope.putResult("openedAt", now);
        return new WalletOpened(command.owner(), now);
    }

    @OnCommand(produces = {WalletCredited.class, BonusAwarded.class})
    public Decision onCommand(CreditWithBonus command, DecideScope scope) {
        if (command.amount() < 0 || command.bonus() < 0) {
            return Decision.reject(
                WalletRejections.INVALID_CREDIT,
                "Amount and bonus must be non-negative."
            );
        }
        if (command.amount() == 0 && command.bonus() == 0) {
            return Decision.NoOp.INSTANCE;
        }
        scope.putResult("balanceAfter", state.getBalance() + command.amount());
        if (command.bonus() == 0) {
            return Decision.events(new WalletCredited(command.amount()));
        }
        if (command.amount() == 0) {
            return Decision.events(new BonusAwarded(command.bonus()));
        }
        return Decision.events(
            new WalletCredited(command.amount()),
            new BonusAwarded(command.bonus())
        );
    }
}
