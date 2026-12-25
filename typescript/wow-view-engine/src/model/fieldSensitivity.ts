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
 * `mask`), or by what the dataset's `access` masks of its own columns or of a
 * joined dataset's. A masked value is no id and no name: nothing is looked up
 * by it.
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
 * Every column name masked by the dataset's `access` policy, combining direct
 * `maskedColumns` and all `joinMasks[].columns` without duplicates.
 */
export function maskedColumnsOf(
  access: DatasetAccessDescriptor | undefined,
): ReadonlySet<string> {
  const columns = new Set<string>(access?.maskedColumns ?? []);
  for (const joinMask of access?.joinMasks ?? []) {
    for (const column of joinMask.columns) {
      columns.add(column);
    }
  }
  return columns;
}

/**
 * Whether the dataset's `access` masks the column `name`, a joined one included.
 * @experimental
 */
export function isMaskedColumn(
  name: string,
  access: DatasetAccessDescriptor | undefined,
): boolean {
  return (
    access?.maskedColumns?.includes(name) === true ||
    access?.joinMasks?.some(mask => mask.columns.includes(name)) === true
  );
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

/** Copies a `SensitivityDescriptor` into a `FieldSensitivity`. */
export function fieldSensitivityOf(
  described: SensitivityDescriptor,
): FieldSensitivity {
  return {
    level: described.level,
    comparable: described.comparable,
    ...(described.aggregatable === undefined
      ? {}
      : { aggregatable: described.aggregatable }),
    ...(described.mask === undefined ? {} : { mask: described.mask }),
  };
}

/**
 * Monotonically tightens an existing `FieldSensitivity` against a live
 * `SensitivityDescriptor` (or another `FieldSensitivity`): keeps the stricter
 * level, tightens `comparable` (`&&`), tightens `aggregatable` (refusing
 * unless both explicitly grant `true`), and preserves any non-empty `mask`.
 */
export function tightenSensitivity(
  own: FieldSensitivity | undefined,
  live: FieldSensitivity,
): FieldSensitivity {
  if (own === undefined) return fieldSensitivityOf(live);
  const level =
    sensitivityRank(live.level) > sensitivityRank(own.level)
      ? live.level
      : own.level;
  const comparable = own.comparable && live.comparable;
  const aggregatable =
    own.aggregatable === false || live.aggregatable === false
      ? false
      : own.aggregatable === true && live.aggregatable === true
        ? true
        : undefined;
  const mask = hasNonEmptyMask(own)
    ? own.mask
    : hasNonEmptyMask(live)
      ? live.mask
      : undefined;
  return {
    level,
    comparable,
    ...(aggregatable === undefined ? {} : { aggregatable }),
    ...(mask === undefined ? {} : { mask }),
  };
}
