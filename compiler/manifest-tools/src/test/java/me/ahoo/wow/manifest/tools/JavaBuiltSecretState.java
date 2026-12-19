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

import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonPOJOBuilder;

import java.util.Objects;

/**
 * A state read through its builder, which sets a field of another name than the property it writes; the snapshot
 * probe cannot build it: its builder requires a code.
 */
@JsonDeserialize(builder = JavaBuiltSecretState.Builder.class)
public class JavaBuiltSecretState {
    private UpCode hidden;

    private JavaBuiltSecretState(UpCode hidden) {
        this.hidden = hidden;
    }

    public UpCode getSecret() {
        return hidden;
    }

    public void rekey(UpCode code) {
        hidden = code;
    }

    /** Builds the state from its written secret. */
    @JsonPOJOBuilder(withPrefix = "with")
    public static class Builder {
        private UpCode secret;

        public Builder withSecret(UpCode secret) {
            this.secret = secret;
            return this;
        }

        public JavaBuiltSecretState build() {
            return new JavaBuiltSecretState(Objects.requireNonNull(secret, "secret"));
        }
    }
}
