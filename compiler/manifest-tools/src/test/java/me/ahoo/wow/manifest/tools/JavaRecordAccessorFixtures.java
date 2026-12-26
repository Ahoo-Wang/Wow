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

import io.swagger.v3.oas.annotations.media.Schema;
import me.ahoo.wow.api.query.annotation.QueryTemporal;
import me.ahoo.wow.api.query.annotation.Sensitive;
import me.ahoo.wow.api.query.annotation.SensitivityLevel;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.concurrent.TimeUnit;

/**
 * Java record fixtures carrying query and description annotations on explicit record component accessors and on
 * interface accessors the records implement.
 */
public final class JavaRecordAccessorFixtures {
    private JavaRecordAccessorFixtures() {
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
    public @interface ConfidentialAccessor {
    }

    public record ExplicitAccessorRecord(String pin, String secretCode, long createdAt, String note) {
        @Override
        @Sensitive(level = SensitivityLevel.DISPLAY)
        public String pin() {
            return pin;
        }

        @Override
        @ConfidentialAccessor
        public String secretCode() {
            return secretCode;
        }

        @Override
        @QueryTemporal(unit = TimeUnit.SECONDS)
        public long createdAt() {
            return createdAt;
        }

        @Override
        @Schema(description = "plain note")
        public String note() {
            return note;
        }
    }

    public interface RecordContract {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        String token();

        @QueryTemporal(unit = TimeUnit.SECONDS)
        long updatedAt();
    }

    public record InheritedAccessorRecord(String token, long updatedAt) implements RecordContract {
    }

    public record LoosenedAccessorRecord(String token, long updatedAt) implements RecordContract {
        @Override
        @Sensitive(level = SensitivityLevel.DISPLAY)
        public String token() {
            return token;
        }
    }
}
