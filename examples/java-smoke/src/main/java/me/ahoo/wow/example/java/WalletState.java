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

/**
 * The wallet's state: tracks principal balance, awarded bonus, and the decision timestamp at which it opened.
 */
public class WalletState {
    private String owner = "";
    private long openedAt;
    private long balance;
    private long bonusTotal;

    public String getOwner() {
        return owner;
    }

    public void setOwner(String owner) {
        this.owner = owner;
    }

    public long getOpenedAt() {
        return openedAt;
    }

    public void setOpenedAt(long openedAt) {
        this.openedAt = openedAt;
    }

    public long getBalance() {
        return balance;
    }

    public void setBalance(long balance) {
        this.balance = balance;
    }

    public long getBonusTotal() {
        return bonusTotal;
    }

    public void setBonusTotal(long bonusTotal) {
        this.bonusTotal = bonusTotal;
    }

    public void onSourcing(WalletOpened event) {
        owner = event.owner();
        openedAt = event.openedAt();
    }

    public void onSourcing(WalletCredited event) {
        balance += event.amount();
    }

    public void onSourcing(BonusAwarded event) {
        bonusTotal += event.bonus();
    }
}
