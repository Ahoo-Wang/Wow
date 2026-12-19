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

import type { ToolJsonObject, ToolJsonValue } from '../dsl/toolContract.js';
import { setOwnKey } from './ownKeys.js';

/** Default soft UTF-8 byte budget for tool responses (24 KiB). */
export const DEFAULT_MAX_OUTPUT_BYTES = 24_576;

const UTF8_ENCODER = new TextEncoder();

/** Returns the UTF-8 encoded byte length of `text`. */
export function utf8ByteLength(text: string): number {
  return UTF8_ENCODER.encode(text).byteLength;
}

/** Returns the UTF-8 encoded byte length of `value` serialized as JSON. */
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
 * Truncates a string to fit within `maxBytes` UTF-8 bytes, appending `'...'`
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
