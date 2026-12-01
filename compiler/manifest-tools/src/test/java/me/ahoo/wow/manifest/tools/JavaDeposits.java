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
package me.ahoo.wow.manifest.tools;

/**
 * A Java command's body, as a record and as a bean, before and after a property is added to it (#7534): a reference
 * Wow's JSON reads as null when a body leaves it out; a primitive it refuses absent from a record's creator, and gives
 * its zero absent from a bean.
 */
public final class JavaDeposits {
    private JavaDeposits() {
    }

    public record Deposit(long amount) {
    }

    public record Noted(long amount, String note) {
    }

    public record Prioritized(long amount, int priority) {
    }

    public static class Bean {
        private long amount;

        public long getAmount() {
            return amount;
        }

        public void setAmount(long amount) {
            this.amount = amount;
        }
    }

    public static class NotedBean extends Bean {
        private String note;

        public String getNote() {
            return note;
        }

        public void setNote(String note) {
            this.note = note;
        }
    }

    public static class PrioritizedBean extends Bean {
        private int priority;

        public int getPriority() {
            return priority;
        }

        public void setPriority(int priority) {
            this.priority = priority;
        }
    }
}
