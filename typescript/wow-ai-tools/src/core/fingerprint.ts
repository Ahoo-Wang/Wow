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

import { setOwnKey } from './ownKeys.js';

const FNV1A_OFFSET_BASIS = 0x811c9dc5;
const FNV1A_PRIME = 0x01000193;

function canonicalize(value: unknown, ancestors: Set<object>): unknown {
  if (typeof value === 'bigint') return value.toString();
  if (value === null || typeof value !== 'object') return value;
  if (value instanceof Date) {
    return Number.isNaN(value.getTime()) ? null : value.toISOString();
  }
  if (ancestors.has(value)) return '[circular]';
  ancestors.add(value);
  try {
    if (Array.isArray(value)) {
      return value.map(item => canonicalize(item, ancestors));
    }
    const record = value as Record<string, unknown>;
    const out: Record<string, unknown> = {};
    for (const key of Object.keys(record).sort()) {
      const entry = record[key];
      if (entry !== undefined) {
        setOwnKey(out, key, canonicalize(entry, ancestors));
      }
    }
    return out;
  } finally {
    ancestors.delete(value);
  }
}

/**
 * Produces a deterministic, key-order-independent canonical JSON string for
 * anti-TOCTOU payload comparison.
 * @experimental
 */
export function stableFingerprint(value: unknown): string {
  return JSON.stringify(canonicalize(value, new Set()));
}

/**
 * Computes a compact, deterministic FNV-1a fingerprint from the canonical
 * key-order-independent JSON representation of `value`.
 * @experimental
 */
export function computeStableFingerprint(value: unknown): string {
  const canonical = stableFingerprint(value) ?? '';
  let hash = FNV1A_OFFSET_BASIS;
  for (let i = 0; i < canonical.length; i += 1) {
    hash ^= canonical.charCodeAt(i);
    hash = Math.imul(hash, FNV1A_PRIME);
  }
  return (hash >>> 0).toString(16).padStart(8, '0');
}
