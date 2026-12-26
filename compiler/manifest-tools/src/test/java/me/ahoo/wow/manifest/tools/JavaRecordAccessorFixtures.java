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
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import io.swagger.v3.oas.annotations.media.Schema;
import me.ahoo.wow.api.query.annotation.QueryAlias;
import me.ahoo.wow.api.query.annotation.QueryDecimal;
import me.ahoo.wow.api.query.annotation.QueryDuration;
import me.ahoo.wow.api.query.annotation.QueryIndex;
import me.ahoo.wow.api.query.annotation.QueryMoney;
import me.ahoo.wow.api.query.annotation.QueryReference;
import me.ahoo.wow.api.query.annotation.QueryTemporal;
import me.ahoo.wow.api.query.annotation.QueryText;
import me.ahoo.wow.api.query.annotation.Sensitive;
import me.ahoo.wow.api.query.annotation.SensitivityLevel;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Java record fixtures carrying query, sensitivity, description, default-value, and value-type annotations across
 * record components, explicit accessors, JavaBean getters, and implemented interfaces.
 */
public final class JavaRecordAccessorFixtures {
    private JavaRecordAccessorFixtures() {
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
    public @interface ConfidentialAccessor {
    }

    public record ExplicitAccessorRecord(
        String pin,
        String secretCode,
        long createdAt,
        String note,
        String status,
        @JsonProperty("renamed_pin") String renamedPin
    ) {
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

        @Override
        @JsonProperty(defaultValue = "open")
        public String status() {
            return status;
        }

        @Override
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        public String renamedPin() {
            return renamedPin;
        }
    }

    public record ComponentAnnotatedRecord(
        @QueryTemporal(unit = TimeUnit.SECONDS) long createdAt,
        @QueryDecimal(scale = 2) BigDecimal rate,
        @QueryMoney(currency = "CNY", scale = 2) BigDecimal total,
        @QueryDuration(unit = TimeUnit.SECONDS) int timeout,
        @QueryReference(aggregate = "member") String buyerId,
        @QueryIndex(name = "idx_code") @QueryIndex(name = "idx_code_alt") String code,
        @QueryAlias({"state.remark"}) @QueryText String body,
        @Sensitive(level = SensitivityLevel.DISPLAY) String email
    ) {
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

    public interface GenericContract<T> {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        T secret();
    }

    public record GenericInheritedRecord(String secret) implements GenericContract<String> {
    }

    public interface BeanReadModel {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        String getAccessKeySecret();

        @QueryTemporal(unit = TimeUnit.SECONDS)
        long getCreatedAt();

        @Schema(description = "inherited bean description")
        String getLabel();
    }

    public record BeanInterfaceRecord(
        String accessKeySecret,
        long createdAt,
        String label,
        String directBeanSecret
    ) implements BeanReadModel {
        @Override
        public String getAccessKeySecret() {
            return accessKeySecret;
        }

        @Override
        public long getCreatedAt() {
            return createdAt;
        }

        @Override
        public String getLabel() {
            return label;
        }

        @Sensitive(level = SensitivityLevel.DISPLAY)
        @Schema(description = "direct bean description")
        public String getDirectBeanSecret() {
            return directBeanSecret;
        }
    }

    public record SensitiveJsonValueRecord(@JsonValue @Sensitive(level = SensitivityLevel.DISPLAY) String value) {
    }

    public interface SensitiveValueContract {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        String value();
    }

    public record ExplicitAccessorJsonValueRecord(@JsonValue String value) implements SensitiveValueContract {
        @Override
        public String value() {
            return value;
        }
    }

    public record HolderOfJsonValueRecord(
        SensitiveJsonValueRecord iban,
        CustomMethodJsonValueRecord custom,
        ExplicitAccessorJsonValueRecord inheritedValue
    ) {
    }

    public record CustomMethodJsonValueRecord(String raw) {
        @JsonValue
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        public String encoded() {
            return raw;
        }
    }

    public record ConflictingTemporalRecord(@QueryTemporal(unit = TimeUnit.SECONDS) long createdAt) {
        @Override
        @QueryTemporal(unit = TimeUnit.MILLISECONDS)
        public long createdAt() {
            return createdAt;
        }
    }

    public record SensitiveJsonKeyRecord(@JsonKey String id) {
        @Override
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        public String id() {
            return id;
        }
    }

    public record MapKeyedBySensitiveRecord(Map<SensitiveJsonKeyRecord, String> entries) {
    }
}
