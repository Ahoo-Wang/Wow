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

import type { ToolCallContext } from './contract.js';

export { computeStableFingerprint, stableFingerprint } from './fingerprint.js';

/**
 * Default maximum number of pending confirmation snapshots retained per store.
 * @experimental
 */
export const DEFAULT_MAX_SNAPSHOTS = 16;

/**
 * Default lifetime of a confirmation snapshot in milliseconds (10 minutes).
 * @experimental
 */
export const DEFAULT_SNAPSHOT_TTL_MS = 600_000;

interface SnapshotEntry<T> {
  readonly value: T;
  readonly expiresAt: number;
  readonly cleanup: () => void;
}

/**
 * Options configuring {@link ConfirmationSnapshotStore}.
 * @experimental
 */
export interface ConfirmationSnapshotStoreOptions {
  /** Maximum number of retained entries before oldest eviction; defaults to `16`. */
  readonly maxEntries?: number;
  /** Entry lifetime in milliseconds; defaults to `600_000` (10 minutes). */
  readonly ttlMs?: number;
  /** Clock provider returning epoch milliseconds; defaults to `Date.now`. */
  readonly now?: () => number;
}

/**
 * Bounded LRU + TTL store for anti-TOCTOU confirmation snapshots.
 *
 * Bounded LRU eviction (`maxEntries = 16`) combined with TTL expiration
 * (`ttlMs = 600_000`, 10 minutes) is the primary reclamation mechanism, with
 * optional `AbortSignal` cleanup when supplied.
 * @experimental
 */
export class ConfirmationSnapshotStore<T> {
  private readonly entries = new Map<string, SnapshotEntry<T>>();
  private readonly maxEntries: number;
  private readonly ttlMs: number;
  private readonly now: () => number;

  constructor(options?: ConfirmationSnapshotStoreOptions) {
    this.maxEntries = Math.max(
      0,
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
   * reached.
   */
  put(key: string, value: T, signal?: AbortSignal): void {
    this.pruneExpired();
    this.delete(key);
    if (signal?.aborted || this.maxEntries <= 0) return;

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
      cleanup: () => {
        signal?.removeEventListener('abort', onAbort);
      },
    });
  }

  /** Returns the live snapshot stored under `key`, or `undefined` if missing or expired. */
  get(key: string): T | undefined {
    this.pruneExpired();
    return this.entries.get(key)?.value;
  }

  /** Consumes and removes the live snapshot stored under `key`. */
  take(key: string): T | undefined {
    this.pruneExpired();
    const entry = this.entries.get(key);
    if (!entry) return undefined;
    this.delete(key);
    return entry.expiresAt >= this.now() ? entry.value : undefined;
  }

  /** Removes the snapshot stored under `key`, if any. */
  delete(key: string): void {
    const existing = this.entries.get(key);
    if (!existing) return;
    existing.cleanup();
    this.entries.delete(key);
  }

  /** Removes all retained snapshots and detaches any abort listeners. */
  clear(): void {
    for (const entry of this.entries.values()) {
      entry.cleanup();
    }
    this.entries.clear();
  }

  private pruneExpired(): void {
    const current = this.now();
    for (const [key, entry] of this.entries) {
      if (entry.expiresAt < current) {
        entry.cleanup();
        this.entries.delete(key);
      }
    }
  }
}

/**
 * Builds the composite anti-TOCTOU confirmation snapshot key
 * `${ctx.turnId ?? ''}#${ctx.callId}` from a tool call context so two turns
 * reusing the same `callId` never collide. Falls back to `fallback` when
 * `ctx.callId` is absent.
 * @experimental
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
 * Builds a turn-scoped composite snapshot key (`${turnId ?? ''}#${callId}`), or
 * returns `undefined` when `ctx.callId` is absent.
 */
export function optionalSnapshotKeyOf(
  ctx: Pick<ToolCallContext, 'turnId' | 'callId'>,
): string | undefined {
  return ctx.callId ? `${ctx.turnId ?? ''}#${ctx.callId}` : undefined;
}
