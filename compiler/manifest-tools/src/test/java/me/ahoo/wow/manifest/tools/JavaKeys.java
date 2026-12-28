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

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonKey;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.annotation.JsonValue;
import org.jspecify.annotations.Nullable;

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

    /** A Java key whose {@code @JsonKey} output disagrees with its single-String constructor (#11159). */
    public static final class MismatchedOnMethod {
        public final String code;

        public MismatchedOnMethod(String code) {
            this.code = code;
        }

        @JsonKey
        public String key() {
            return "j:" + code;
        }
    }

    /** A Java multi-field key whose {@code @JsonKey} always returns a constant wire key (#11159). */
    public static final class ConstantMulti {
        public final String code;
        public final boolean active;

        public ConstantMulti(String code, boolean active) {
            this.code = code;
            this.active = active;
        }

        public static ConstantMulti fromString(String key) {
            return new ConstantMulti(key, true);
        }

        @JsonKey
        public String key() {
            return "fixed";
        }
    }

    /** A Java polymorphic hierarchy with a {@code @Nullable @JsonValue} subtype (#11159). */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(@JsonSubTypes.Type(value = NullableJavaSub.class, name = "sub"))
    public interface JavaPoly {
    }

    public static final class NullableJavaSub implements JavaPoly {
        private final String value;

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public NullableJavaSub(@Nullable String value) {
            this.value = value;
        }

        @Nullable
        @JsonValue
        public String value() {
            return value;
        }
    }

    /** A Java generic polymorphic interface with a {@code @JsonValue} subtype (#11159 PJV-3). */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(@JsonSubTypes.Type(value = JavaDone.class, name = "done"))
    public interface JavaRes<T> {
    }

    @JsonTypeName("done")
    public static final class JavaDone<T> implements JavaRes<T> {
        private final T value;

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public JavaDone(T value) {
            this.value = value;
        }

        @JsonValue
        public T value() {
            return value;
        }
    }

    /** A valid Java record key with a non-key component (#11159). */
    public record RecordKey(@JsonKey String code, int seq) {
        public static RecordKey fromString(String code) {
            return new RecordKey(code, 0);
        }
    }

    /** A Java record key whose {@code @JsonKey} always writes a constant wire key (#11159). */
    public record ConstantRecordKey(String code, int seq) {
        public static ConstantRecordKey fromString(String code) {
            return new ConstantRecordKey(code, 0);
        }

        @JsonKey
        public String wireKey() {
            return "const";
        }
    }

    /** A Java int-only {@code @JsonKey} class exercising non-String Java constructor fallback (#11159). */
    public static final class IntOnlyKey {
        public final int id;

        public IntOnlyKey(int id) {
            this.id = id;
        }

        public static IntOnlyKey valueOf(String text) {
            return new IntOnlyKey(Integer.parseInt(text));
        }

        @JsonKey
        public String wireKey() {
            return Integer.toString(id);
        }
    }

    /** A Java polymorphic hierarchy with a {@code @Nullable @JsonValue} field (#11159). */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(@JsonSubTypes.Type(value = NullableJavaFieldSub.class, name = "f"))
    public interface JavaFieldPoly {
    }

    public static final class NullableJavaFieldSub implements JavaFieldPoly {
        @Nullable
        @JsonValue
        public final String value;

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public NullableJavaFieldSub(@Nullable String value) {
            this.value = value;
        }
    }

    /** A Java polymorphic hierarchy with a non-null {@code @JsonValue} record subtype (#11159). */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(@JsonSubTypes.Type(value = NonNullJavaRecordSub.class, name = "r"))
    public interface JavaRecordPoly {
    }

    public record NonNullJavaRecordSub(@JsonValue String value) implements JavaRecordPoly {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public NonNullJavaRecordSub {
        }
    }

    /** A Java polymorphic hierarchy with a {@code @Nullable @JsonValue} record subtype (#11159). */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(@JsonSubTypes.Type(value = NullableJavaRecordSub.class, name = "nr"))
    public interface NullableJavaRecordPoly {
    }

    public record NullableJavaRecordSub(@Nullable @JsonValue String value) implements NullableJavaRecordPoly {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public NullableJavaRecordSub {
        }
    }

    /** A Java generic polymorphic interface whose subtype inherits {@code @JsonValue} from a generic superclass (#11159). */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
    @JsonSubTypes(@JsonSubTypes.Type(value = JavaChildDone.class, name = "child"))
    public interface JavaInheritedRes<T> {
    }

    public abstract static class JavaBaseDone<T> implements JavaInheritedRes<T> {
        private final T value;

        protected JavaBaseDone(T value) {
            this.value = value;
        }

        @JsonValue
        public T value() {
            return value;
        }
    }

    @JsonTypeName("child")
    public static final class JavaChildDone<T> extends JavaBaseDone<T> {
        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public JavaChildDone(T value) {
            super(value);
        }
    }

    /** An unconstructible Java parameter type for overloaded constructor fallback tests (#11159). */
    public static final class OpaqueParam {
        private final Object marker;

        private OpaqueParam(Object marker) {
            this.marker = marker;
        }

        public Object marker() {
            return marker;
        }
    }

    /** A Java key whose constructor validates length, rejecting early battery strings before matching (#11159). */
    public static final class ValidatingIsoKey {
        public final String code;

        public ValidatingIsoKey(String code) {
            if (code == null || code.length() != 2) {
                throw new IllegalArgumentException("2-char code required: " + code);
            }
            this.code = code;
        }

        @JsonKey
        public String wireKey() {
            return "j:" + code;
        }
    }

    /**
     * A Java key with an overloaded unconstructible constructor and a null reference field, marking samples untrusted
     * (#11159).
     */
    public static final class OverloadedNullFieldKey {
        public final String code;
        @Nullable
        public final String note;

        public OverloadedNullFieldKey(OpaqueParam ignored) {
            throw new IllegalStateException("unconstructible overload");
        }

        public OverloadedNullFieldKey(String code) {
            this.code = code;
            this.note = null;
        }

        @JsonKey
        public String wireKey() {
            return code;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof OverloadedNullFieldKey that)) {
                return false;
            }
            return java.util.Objects.equals(code, that.code) && java.util.Objects.equals(note, that.note);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(code, note);
        }
    }

    /** A Java multi-field key whose constructor parameter name differs from its field name (#11159). */
    public static final class RenamedCtorParamKey {
        public final String code;
        public final int seq;

        public RenamedCtorParamKey(String rawCode, int seq) {
            this.code = rawCode;
            this.seq = seq;
        }

        public static RenamedCtorParamKey fromString(String key) {
            return new RenamedCtorParamKey(key, 0);
        }

        @JsonKey
        public String wireKey() {
            return code.toLowerCase();
        }
    }
}
