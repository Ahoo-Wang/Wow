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

import com.fasterxml.jackson.annotation.JsonProperty;
import me.ahoo.wow.api.annotation.Access;

/**
 * Java access methods (#7849): `@Access` stands on a method alone in Java (its Java target is {@code METHOD}). Each
 * class is a supertype of a Kotlin state, as the compiler's rows had them, but {@link Direct} and {@link DirectShown},
 * states themselves.
 */
public final class JavaAccessSites {
    private JavaAccessSites() {
    }

    /** The getter of a field marked write-only. */
    public abstract static class MarkedField {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        private String code = "";

        @Access
        public String getCode() {
            return code;
        }
    }

    /** A getter beside a setter marked write-only. */
    public abstract static class MarkedSetter {
        private String token = "";

        @Access
        public String getToken() {
            return token;
        }

        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        public void setToken(String token) {
            this.token = token;
        }
    }

    /** An `is` getter returning a boolean, of a field marked write-only. */
    public abstract static class MarkedBooleanField {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        private boolean open;

        @Access
        public boolean isOpen() {
            return open;
        }
    }

    /** An `is` method returning a string: no getter, whatever its field says. */
    public abstract static class NonBooleanIs {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        private String named = "";

        @Access
        public String isNamed() {
            return named;
        }
    }

    /** A Java state itself: the getter of a field marked write-only. */
    public static final class Direct {
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        private String code = "";

        @Access
        public String getCode() {
            return code;
        }
    }

    /** A Java state itself: a getter beside its setter, unmarked. */
    public static final class DirectShown {
        private String shown = "";

        @Access
        public String getShown() {
            return shown;
        }

        public void setShown(String shown) {
            this.shown = shown;
        }
    }
}
