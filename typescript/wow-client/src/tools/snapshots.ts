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
  ToolCallContext,
  ToolJsonObject,
  ToolJsonValue,
} from '../dsl/toolContract.js';
import { setOwnKey } from './ownKeys.js';

/** Default maximum number of pending confirmation snapshots retained per store. */
export const DEFAULT_MAX_SNAPSHOTS = 16;

/** Default lifetime of a confirmation snapshot in milliseconds (10 minutes). */
export const DEFAULT_SNAPSHOT_TTL_MS = 600_000;

interface SnapshotEntry<T> {
  readonly value: T;
  readonly expiresAt: number;
  readonly cleanup: () => void;
}

/**
 * Produces a deterministic canonical JSON string with sorted object keys for
 * anti-TOCTOU payload comparison.
 */
export function stableFingerprint(value: ToolJsonValue): string {
  return JSON.stringify(canonicalize(value));
}

function canonicalize(value: ToolJsonValue): ToolJsonValue {
  if (value === null || typeof value !== 'object') return value;
  if (Array.isArray(value)) return value.map(item => canonicalize(item));
  const obj = value as ToolJsonObject;
  const sorted: Record<string, ToolJsonValue> = {};
  for (const key of Object.keys(obj).sort()) {
    setOwnKey(sorted, key, canonicalize(obj[key]));
  }
  return sorted;
}

/**
 * Builds the composite anti-TOCTOU confirmation snapshot key
 * `${ctx.turnId ?? ''}#${ctx.callId}` from a tool call context so that two
 * turns reusing the same `callId` never collide.
 *
 * When `ctx.callId` is absent, falls back to `${ctx.turnId ?? ''}#${fallback}`
 * (or `${ctx.turnId ?? ''}#` when no fallback is supplied).
 */
export function snapshotKeyOf(
  ctx: Pick<ToolCallContext, 'turnId' | 'callId'>,
  fallback?: string,
): string {
  const turnPrefix = ctx.turnId ?? '';
  if (ctx.callId !== undefined && ctx.callId !== '') {
    return `${turnPrefix}#${ctx.callId}`;
  }
  return fallback !== undefined
    ? `${turnPrefix}#${fallback}`
    : `${turnPrefix}#`;
}

/**
 * Bounded LRU store for anti-TOCTOU confirmation snapshots.
 *
 * Bounded LRU eviction (`maxEntries = 16`) combined with TTL expiration
 * (`ttlMs = 600_000`, 10 minutes) is the **primary reclamation mechanism**.
 * Host runtimes such as `prajna-chat-sdk` (`bounded()`) wrap `confirmation()`
 * in a short-lived local `AbortController` and detach outer abort forwarding as
 * soon as `confirmation()` returns, so `confirmation()`'s `ctx.signal` does
 * not fire if the user later clicks Deny or Stop. Passing an optional `signal`
 * to {@link put} remains supported as a harmless best-effort hook without
 * relying on it for memory safety.
 */
export class ConfirmationSnapshotStore<T> {
  private readonly entries = new Map<string, SnapshotEntry<T>>();
  private readonly maxEntries: number;
  private readonly ttlMs: number;
  private readonly now: () => number;

  constructor(options?: {
    readonly maxEntries?: number;
    readonly ttlMs?: number;
    readonly now?: () => number;
  }) {
    this.maxEntries = Math.max(
      1,
      Math.min(
        DEFAULT_MAX_SNAPSHOTS,
        options?.maxEntries ?? DEFAULT_MAX_SNAPSHOTS,
      ),
    );
    this.ttlMs = Math.max(1, options?.ttlMs ?? DEFAULT_SNAPSHOT_TTL_MS);
    this.now = options?.now ?? Date.now;
  }

  /** Number of currently retained non-expired snapshots. */
  get size(): number {
    this.pruneExpired();
    return this.entries.size;
  }

  /**
   * Stores a confirmation snapshot under `key`, pruning expired entries and
   * evicting least-recently-inserted entries once capacity (`maxEntries`) is
   * reached. Optional `signal` cleanup is best-effort only; bounded LRU + TTL
   * is the primary reclamation mechanism.
   */
  put(key: string, value: T, signal?: AbortSignal): void {
    this.pruneExpired();
    this.delete(key);
    if (signal?.aborted) return;

    while (this.entries.size >= this.maxEntries) {
      const oldestKey = this.entries.keys().next().value;
      if (oldestKey !== undefined) this.delete(oldestKey);
    }

    const onAbort = () => {
      this.delete(key);
    };
    signal?.addEventListener('abort', onAbort, { once: true });
    this.entries.set(key, {
      value,
      expiresAt: this.now() + this.ttlMs,
      cleanup: () => signal?.removeEventListener('abort', onAbort),
    });
  }

  /** Consumes and returns the snapshot for `key`, or `undefined` if missing or expired. */
  consume(key: string): T | undefined {
    const entry = this.entries.get(key);
    if (entry === undefined) return undefined;
    this.entries.delete(key);
    entry.cleanup();
    if (this.now() > entry.expiresAt) return undefined;
    return entry.value;
  }

  /** Removes a stored snapshot and detaches its abort listener. */
  delete(key: string): void {
    const existing = this.entries.get(key);
    if (existing === undefined) return;
    this.entries.delete(key);
    existing.cleanup();
  }

  private pruneExpired(): void {
    const current = this.now();
    for (const [key, entry] of this.entries) {
      if (current > entry.expiresAt) {
        this.entries.delete(key);
        entry.cleanup();
      }
    }
  }
}
