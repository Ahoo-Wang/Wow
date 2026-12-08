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

import com.fasterxml.jackson.annotation.JsonKey;

/** Java classes that say how they are written as a map's key (#7833): by a {@code @JsonKey} field or method. */
public final class JavaKeys {
    private JavaKeys() {
    }

    /** A key written by its {@code @JsonKey} field. */
    public static final class OnField {
        @JsonKey
        public final String holder;
        public final String number;

        public OnField(String holder, String number) {
            this.holder = holder;
            this.number = number;
        }

        public static OnField valueOf(String holder) {
            return new OnField(holder, "");
        }
    }

    /** A key written by its {@code @JsonKey} method. */
    public static final class OnMethod {
        public final String holder;
        public final String number;

        public OnMethod(String holder, String number) {
            this.holder = holder;
            this.number = number;
        }

        public static OnMethod fromString(String holder) {
            return new OnMethod(holder, "");
        }

        @JsonKey
        public String key() {
            return holder;
        }
    }
}
