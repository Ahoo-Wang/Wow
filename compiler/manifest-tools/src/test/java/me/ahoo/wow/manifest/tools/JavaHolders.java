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

import com.fasterxml.jackson.annotation.JsonValue;

/** Generic Java value types: one written as its type parameter's value, one whose parameter it does not write. */
public final class JavaHolders {
    private JavaHolders() {
    }

    /** Written as the value its type parameter types. */
    public static class Holder<T> {
        private final T value = null;

        @JsonValue
        public T value() {
            return value;
        }
    }

    /** Written as its text, whatever its type parameter: a phantom type. */
    public static class Phantom<T> {
        public Phantom() {}

        @com.fasterxml.jackson.annotation.JsonCreator(
                mode = com.fasterxml.jackson.annotation.JsonCreator.Mode.DELEGATING)
        public Phantom(String ignored) {}

        @JsonValue
        public String text() {
            return "";
        }
    }
}
