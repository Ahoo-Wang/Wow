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

import type {
  EnumValueDescriptor,
  QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describedField } from '../../capabilities/match.js';
import type { FieldOption, FieldTone } from '../../model/index.js';

/**
 * Extracts a concise display label for one descriptor enum entry.
 * @experimental
 */
export type EnumLabelExtractor = (
  entry: EnumValueDescriptor,
  fieldDescription?: string,
) => string;

/**
 * Options for {@link enumOptionsFromDescriptor}.
 * @experimental
 */
export interface EnumOptionsFromDescriptorOptions {
  /** Optional array element scope path when reading an enum field inside an element. */
  readonly scope?: string;
  /** Custom label normalizer applied to each enum entry; defaults to the trimmed description or stringified value. */
  readonly labelExtractor?: EnumLabelExtractor;
}

function defaultEnumLabel(entry: EnumValueDescriptor): string {
  const description = entry.description?.trim();
  return description && description.length > 0
    ? description
    : String(entry.value);
}

/**
 * Derives `FieldOption[]` from a descriptor field's `enum` values with optional
 * semantic `FieldTone` overlays and a configurable `labelExtractor`.
 * @experimental
 */
export function enumOptionsFromDescriptor(
  descriptor: QueryModelDescriptor | null | undefined,
  path: string,
  tones?: Readonly<Record<string, FieldTone>>,
  options?: EnumOptionsFromDescriptorOptions,
): FieldOption[] {
  if (!descriptor) return [];
  const field = describedField(descriptor, path, options?.scope);
  const values = field?.enum;
  if (!values || values.length === 0) return [];
  const extract = options?.labelExtractor ?? defaultEnumLabel;
  const result: FieldOption[] = [];
  for (const entry of values) {
    if (typeof entry.value !== 'string' && typeof entry.value !== 'number') {
      continue;
    }
    const rawLabel = extract(entry, field.description).trim();
    const label = rawLabel.length > 0 ? rawLabel : String(entry.value);
    const key = String(entry.value);
    const tone =
      tones && Object.prototype.hasOwnProperty.call(tones, key)
        ? tones[key]
        : undefined;
    result.push(
      tone === undefined
        ? { value: entry.value, label }
        : { value: entry.value, label, tone },
    );
  }
  return result;
}
