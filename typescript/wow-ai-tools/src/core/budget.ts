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

import type { ToolJsonObject, ToolJsonValue } from './contract.js';
import { setOwnKey } from './ownKeys.js';

/** Default soft UTF-8 byte budget for read tool outputs (24 KiB). */
export const DEFAULT_MAX_OUTPUT_BYTES = 24_576;

const MIN_OUTPUT_BYTES = 512;

/** Computes the exact UTF-8 byte length of `text` without DOM or Buffer dependencies. */
export function utf8ByteLength(text: string): number {
  let bytes = 0;
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    if (code < 0x80) {
      bytes += 1;
    } else if (code < 0x800) {
      bytes += 2;
    } else if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length) {
      const next = text.charCodeAt(i + 1);
      if (next >= 0xdc00 && next <= 0xdfff) {
        bytes += 4;
        i += 1;
      } else {
        bytes += 3;
      }
    } else {
      bytes += 3;
    }
  }
  return bytes;
}

/** Computes the UTF-8 byte length of `value` serialized as JSON. */
export function jsonByteLength(value: ToolJsonValue): number {
  return utf8ByteLength(JSON.stringify(value));
}

function toToolJsonValueInternal(
  value: unknown,
  active: Set<object>,
): ToolJsonValue {
  if (value === null || value === undefined) return null;
  if (typeof value === 'string' || typeof value === 'boolean') return value;
  if (typeof value === 'number') return Number.isFinite(value) ? value : null;
  if (typeof value === 'bigint') return value.toString();
  if (value instanceof Date) {
    return Number.isFinite(value.getTime()) ? value.toISOString() : null;
  }
  if (Array.isArray(value)) {
    if (active.has(value)) return '[Circular]';
    active.add(value);
    try {
      return value.map(item => toToolJsonValueInternal(item, active));
    } finally {
      active.delete(value);
    }
  }
  if (typeof value === 'object') {
    if (active.has(value)) return '[Circular]';
    active.add(value);
    try {
      const out: Record<string, ToolJsonValue> = {};
      for (const [key, entry] of Object.entries(value)) {
        if (
          entry === undefined ||
          typeof entry === 'function' ||
          typeof entry === 'symbol'
        ) {
          continue;
        }
        setOwnKey(out, key, toToolJsonValueInternal(entry, active));
      }
      return out;
    } finally {
      active.delete(value);
    }
  }
  return String(value);
}

/**
 * Normalizes an arbitrary runtime value into a strict {@link ToolJsonValue},
 * stripping `undefined`, function, and symbol object properties, formatting
 * valid `Date` values as ISO strings, stringifying `bigint`, mapping
 * non-finite numbers and invalid dates to `null`, and guarding circular
 * references with `'[Circular]'`.
 */
export function toToolJsonValue(value: unknown): ToolJsonValue {
  return toToolJsonValueInternal(value, new Set<object>());
}

/**
 * Slices `items` so that `buildEnvelope(sliced, truncated)` stays within
 * `maxBytes` UTF-8 bytes whenever possible, always returning valid JSON.
 */
export function truncateListToBudget<T extends ToolJsonValue>(
  items: readonly T[],
  buildEnvelope: (sliced: readonly T[], truncated: boolean) => ToolJsonObject,
  maxBytes: number = DEFAULT_MAX_OUTPUT_BYTES,
): { readonly payload: ToolJsonObject; readonly truncated: boolean } {
  const full = buildEnvelope(items, false);
  if (jsonByteLength(full) <= maxBytes) {
    return { payload: full, truncated: false };
  }
  let low = 0;
  let high = items.length;
  let best = buildEnvelope([], true);
  while (low < high) {
    const mid = Math.ceil((low + high) / 2);
    const candidate = buildEnvelope(items.slice(0, mid), true);
    if (jsonByteLength(candidate) <= maxBytes) {
      best = candidate;
      low = mid;
    } else {
      high = mid - 1;
    }
  }
  return { payload: best, truncated: true };
}

/**
 * Truncates `text` to fit within `maxBytes` UTF-8 bytes, appending `'...'`
 * when shortened.
 */
export function truncateTextToBudget(text: string, maxBytes: number): string {
  if (utf8ByteLength(text) <= maxBytes) return text;
  const suffix = '...';
  const budget = Math.max(0, maxBytes - utf8ByteLength(suffix));
  let low = 0;
  let high = text.length;
  while (low < high) {
    const mid = Math.ceil((low + high) / 2);
    if (utf8ByteLength(text.slice(0, mid)) <= budget) {
      low = mid;
    } else {
      high = mid - 1;
    }
  }
  return `${text.slice(0, low)}${suffix}`;
}

/** One progressive shrinking step applied when an output exceeds its soft byte budget. */
export type BudgetShrinkStep<T extends ToolJsonObject> = (
  current: T,
) => T | null;

/**
 * Enforces a soft UTF-8 byte budget on a JSON tool payload by applying ordered
 * shrink steps until the serialized payload fits within `maxBytes`. Guarantees
 * the returned object is always complete, valid JSON and flags `outputTruncated`.
 */
export function applyOutputBudget<T extends ToolJsonObject>(
  payload: T,
  maxBytes: number = DEFAULT_MAX_OUTPUT_BYTES,
  steps: readonly BudgetShrinkStep<T>[] = [],
): T {
  const limit = Math.max(MIN_OUTPUT_BYTES, maxBytes);
  let current: T = { ...payload, outputTruncated: false };
  if (jsonByteLength(current) <= limit) return current;

  let truncated = false;
  for (const step of steps) {
    if (jsonByteLength(current) <= limit) break;
    const next = step(current);
    if (next !== null && next !== current) {
      current = { ...next, outputTruncated: true };
      truncated = true;
    }
  }

  if (jsonByteLength(current) <= limit) {
    return truncated ? { ...current, outputTruncated: true } : current;
  }

  const shrunk = shrinkLargeArrays(current, limit);
  return { ...shrunk, outputTruncated: true };
}

function shrinkLargeArrays<T extends ToolJsonObject>(
  payload: T,
  limit: number,
): T {
  let current: Record<string, ToolJsonValue> = {
    ...payload,
    outputTruncated: true,
  };
  for (let round = 0; round < 10; round += 1) {
    if (jsonByteLength(current) <= limit) break;
    let changed = false;
    for (const [key, value] of Object.entries(current)) {
      if (Array.isArray(value) && value.length > 1) {
        const nextLen = Math.floor(value.length / 2);
        current = { ...current, [key]: value.slice(0, nextLen) };
        changed = true;
      } else if (value !== null && typeof value === 'object') {
        const record = value as ToolJsonObject;
        if (Array.isArray(record.items) && record.items.length > 0) {
          const nextItems = record.items.slice(
            0,
            Math.floor(record.items.length / 2),
          );
          current = {
            ...current,
            [key]: {
              ...record,
              items: nextItems,
              returnedCount: nextItems.length,
              truncated: true,
            },
          };
          changed = true;
        } else if (Array.isArray(record.rows) && record.rows.length > 0) {
          const nextRows = record.rows.slice(
            0,
            Math.floor(record.rows.length / 2),
          );
          current = {
            ...current,
            [key]: {
              ...record,
              rows: nextRows,
              rowCount: nextRows.length,
              truncated: true,
            },
          };
          changed = true;
        }
      }
      if (jsonByteLength(current) <= limit) break;
    }
    if (!changed) break;
  }
  return current as T;
}
