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

const DEFAULT_MAX_ENTRIES = 16;
const DEFAULT_TTL_MS = 10 * 60 * 1000;

interface StoredSnapshot<T> {
  readonly value: T;
  readonly expiresAt: number;
  readonly cleanup: () => void;
}

/**
 * Bounded LRU (`maxEntries = 16`) + TTL (`10 min`) store for anti-TOCTOU
 * confirmation snapshots across P2 write tools.
 *
 * Bounded LRU + TTL is the **primary reclamation mechanism**: confirmation
 * hosts may wrap `confirmation()` in a short-lived local `AbortController`
 * that detaches immediately when `confirmation()` returns rather than firing
 * `ctx.signal` if the user later clicks Deny or Stop. An optional `signal`
 * listener is still attached harmlessly when provided.
 */
export class ConfirmationSnapshotStore<T> {
  private readonly entries = new Map<string, StoredSnapshot<T>>();
  private readonly maxEntries: number;
  private readonly ttlMs: number;
  private readonly now: () => number;

  constructor(options?: {
    readonly maxEntries?: number;
    readonly ttlMs?: number;
    readonly now?: () => number;
  }) {
    this.maxEntries = options?.maxEntries ?? DEFAULT_MAX_ENTRIES;
    this.ttlMs = options?.ttlMs ?? DEFAULT_TTL_MS;
    this.now = options?.now ?? (() => Date.now());
  }

  /** Stores a confirmation snapshot keyed by `key`, releasing it when `signal` aborts. */
  set(key: string, value: T, signal?: AbortSignal): void {
    this.pruneExpired();
    this.delete(key);
    if (signal?.aborted) return;

    let cleanup = () => {};
    if (signal) {
      const onAbort = () => {
        this.delete(key);
      };
      signal.addEventListener('abort', onAbort, { once: true });
      cleanup = () => signal.removeEventListener('abort', onAbort);
    }

    this.entries.set(key, {
      value,
      expiresAt: this.now() + this.ttlMs,
      cleanup,
    });

    while (this.entries.size > this.maxEntries) {
      const oldestKey = this.entries.keys().next().value;
      if (oldestKey === undefined) break;
      this.delete(oldestKey);
    }
  }

  /** Consumes and returns a non-expired snapshot for `key`, or `undefined`. */
  take(key: string): T | undefined {
    this.pruneExpired();
    const entry = this.entries.get(key);
    if (!entry) return undefined;
    this.delete(key);
    return entry.expiresAt >= this.now() ? entry.value : undefined;
  }

  /** Deletes a snapshot and detaches its abort listener. */
  delete(key: string): void {
    const existing = this.entries.get(key);
    if (!existing) return;
    existing.cleanup();
    this.entries.delete(key);
  }

  /** Current count of live cached snapshots. */
  get size(): number {
    this.pruneExpired();
    return this.entries.size;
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
 * Builds a turn-scoped composite snapshot key (`${turnId ?? ''}#${callId}`) so
 * identical `callId` values emitted in different turns never collide.
 */
export function snapshotKeyOf(ctx: {
  readonly turnId?: string;
  readonly callId?: string;
}): string | undefined {
  return ctx.callId ? `${ctx.turnId ?? ''}#${ctx.callId}` : undefined;
}

const FNV1A_OFFSET_BASIS = 0x811c9dc5;
const FNV1A_PRIME = 0x01000193;

/** Produces a deterministic key-order-independent JSON fingerprint string. */
export function stableFingerprint(value: unknown): string {
  return JSON.stringify(canonicalize(value, new Set()));
}

/**
 * Computes a compact, deterministic FNV-1a fingerprint from the canonical
 * key-order-independent JSON representation of `value`.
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
      if (entry !== undefined) out[key] = canonicalize(entry, ancestors);
    }
    return out;
  } finally {
    ancestors.delete(value);
  }
}
