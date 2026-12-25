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

import {
  SensitivityLevel,
  sensitivityLevelOf,
  type DatasetAccessDescriptor,
  type SensitivityDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { FieldDefinition } from './field.js';

/**
 * Sensitivity metadata carried from a descriptor's `SensitivityDescriptor`,
 * preserving masking and aggregation boundaries.
 */
export interface FieldSensitivity {
  readonly level: string;
  readonly comparable: boolean;
  readonly aggregationFilterable?: boolean;
  readonly aggregatable?: boolean;
  readonly mask?: string;
}

function hasNonEmptyMask(
  sensitivity: Pick<FieldSensitivity, 'mask'> | undefined,
): boolean {
  return sensitivity?.mask !== undefined && sensitivity.mask !== '';
}

function isHandWrittenPublicLevel(level: unknown): boolean {
  return typeof level === 'string' && level.trim().toLowerCase() === 'public';
}

function sensitivityRank(level: unknown): number {
  if (typeof level !== 'string') return 3;
  if (isHandWrittenPublicLevel(level)) return 0;
  if (sensitivityLevelOf(level) === SensitivityLevel.DISPLAY) return 1;
  return level.trim().toLowerCase() === SensitivityLevel.CONFIDENTIAL ? 2 : 3;
}

/**
 * Whether a field's values come masked: by its sensitivity (any server
 * sensitivity masks the value in every query result, even without `mask`; a
 * hand-written `'public'` level is masked only when it carries a non-empty
 * `mask`), or by what the dataset's `access` masks of its own columns. A
 * masked value is no id and no name: nothing is looked up by it.
 */
export function isMaskedField(
  field: Pick<FieldDefinition, 'name' | 'sensitivity'>,
  access: DatasetAccessDescriptor | undefined,
): boolean {
  const sensitivity = field.sensitivity;
  if (
    sensitivity !== undefined &&
    (hasNonEmptyMask(sensitivity) ||
      !isHandWrittenPublicLevel(sensitivity.level))
  ) {
    return true;
  }
  return isMaskedColumn(field.name, access);
}

/**
 * Every column name masked by the dataset's `access` policy without duplicates.
 */
export function maskedColumnsOf(
  access: DatasetAccessDescriptor | undefined,
): ReadonlySet<string> {
  return new Set<string>(access?.maskedColumns ?? []);
}

/**
 * Whether the dataset's `access` masks the column `name`.
 * @experimental
 */
export function isMaskedColumn(
  name: string,
  access: DatasetAccessDescriptor | undefined,
): boolean {
  return access?.maskedColumns?.includes(name) === true;
}

/**
 * Whether a field's values are withheld from the assistant by its declared
 * sensitivity: a non-empty mask, `comparable !== true`, or any level other
 * than `'public'` (a sensitivity level a reader does not know is read as
 * confidential).
 * @experimental
 */
export function isWithheldField(
  field: Pick<FieldDefinition, 'sensitivity'> | undefined,
): boolean {
  const sensitivity = field?.sensitivity;
  if (sensitivity === undefined) return false;
  if (hasNonEmptyMask(sensitivity)) return true;
  if (sensitivity.comparable !== true) return true;
  if (isHandWrittenPublicLevel(sensitivity.level)) return false;
  return (
    typeof sensitivity.level !== 'string' ||
    sensitivityLevelOf(sensitivity.level) !== undefined
  );
}

/**
 * Copies a live server `SensitivityDescriptor` into a `FieldSensitivity`,
 * normalizing any unrecognized level (including a live `'public'`) fail-closed
 * to `confidential`.
 */
export function fieldSensitivityOf(
  described: SensitivityDescriptor,
): FieldSensitivity {
  const level =
    sensitivityLevelOf(described.level) ?? SensitivityLevel.CONFIDENTIAL;
  return {
    level,
    comparable: described.comparable,
    ...(described.aggregationFilterable === undefined
      ? {}
      : { aggregationFilterable: described.aggregationFilterable }),
    ...(described.aggregatable === undefined
      ? {}
      : { aggregatable: described.aggregatable }),
    ...(described.mask === undefined ? {} : { mask: described.mask }),
  };
}

/**
 * Monotonically tightens an existing `FieldSensitivity` against a live
 * `SensitivityDescriptor` (or another `FieldSensitivity`): normalizes the live
 * level fail-closed via `sensitivityLevelOf` before ranking, keeps the stricter
 * level, tightens `comparable` (`&&`), tightens `aggregationFilterable` and
 * `aggregatable` (refusing unless both explicitly grant `true`), and preserves
 * any non-empty `mask`.
 */
export function tightenSensitivity(
  own: FieldSensitivity | undefined,
  live: FieldSensitivity,
): FieldSensitivity {
  const normalized = fieldSensitivityOf(live);
  if (own === undefined) return normalized;
  const level =
    sensitivityRank(normalized.level) > sensitivityRank(own.level)
      ? normalized.level
      : own.level;
  const comparable = own.comparable && normalized.comparable;
  const aggregationFilterable =
    own.aggregationFilterable === false ||
    normalized.aggregationFilterable === false
      ? false
      : own.aggregationFilterable === true &&
          normalized.aggregationFilterable === true &&
          comparable
        ? true
        : undefined;
  const aggregatable =
    own.aggregatable === false || normalized.aggregatable === false
      ? false
      : own.aggregatable === true && normalized.aggregatable === true
        ? true
        : undefined;
  const mask = hasNonEmptyMask(own)
    ? own.mask
    : hasNonEmptyMask(normalized)
      ? normalized.mask
      : undefined;
  return {
    level,
    comparable,
    ...(aggregationFilterable === undefined ? {} : { aggregationFilterable }),
    ...(aggregatable === undefined ? {} : { aggregatable }),
    ...(mask === undefined ? {} : { mask }),
  };
}
