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
  DescriptorResult,
  QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';

/**
 * Reads one source's descriptor, sending the version already held so an
 * unchanged one answers `notModified` without a body — the shape of
 * wow-client's `QueryModelClient.describe`.
 */
export type Describe = (previous?: string) => Promise<DescriptorResult>;

/**
 * How old a descriptor may be before a trigger checks it again. A service
 * compiles a query model's schema as a node starts, so its descriptor
 * changes with a deployment or a restart (or a dataset's declaration), not
 * on its own: five minutes keeps a long-open view near the current one
 * without asking on every trigger.
 */
export const DESCRIPTOR_MAX_AGE_MS = 5 * 60 * 1000;

/**
 * How long the first view over a source waits for its descriptor before it
 * opens on the definition as declared (capabilities.md 6「取不到时」). A
 * service that takes the connection and never answers would otherwise hold
 * the opening for ever; the read goes on, and narrows the view when it lands.
 */
export const DESCRIBE_DEADLINE_MS = 10 * 1000;

export interface DescriptorCacheOptions {
  /** Milliseconds since the epoch; the runtime environment's clock. */
  now(): number;
  /**
   * Told when a source's descriptor is read for the first time and whenever
   * its version changes — what the views over it run on has changed.
   */
  changed?(key: string, descriptor: QueryModelDescriptor): void;
  /** Told when reading a source's descriptor failed; what was held is kept. */
  failed?(key: string, error: unknown): void;
  maxAge?: number;
}

interface Entry {
  describe: Describe;
  descriptor: QueryModelDescriptor | null;
  /** When the last read settled, answered or failed; `null` before one has. */
  checkedAt: number | null;
  inflight: Promise<void> | null;
}

/**
 * One descriptor per source key (capabilities.md 6): a board of ten panels
 * over one source reads it once, and reads asked for at the same moment
 * share one request. It is never persisted — a descriptor belongs to the
 * deployment, not to anyone's saved work — and a read that fails keeps
 * whatever was held and is tried again at the next trigger past the
 * maximum age.
 *
 * The last answer wins. Replicas may briefly disagree on the version; the
 * cache does not compare them, and the worst case is one extra narrowing.
 */
export class DescriptorCache {
  private readonly options: DescriptorCacheOptions;
  private readonly entries = new Map<string, Entry>();

  constructor(options: DescriptorCacheOptions) {
    this.options = options;
  }

  /** The descriptor held for a source, or `null` when none has been read. */
  current(key: string): QueryModelDescriptor | null {
    return this.entries.get(key)?.descriptor ?? null;
  }

  /**
   * Forgets the source at `key`, along with any read in flight for it: the
   * next `load` asks the current source from scratch.
   */
  drop(key: string): void {
    this.entries.delete(key);
  }

  /**
   * The source's descriptor. The first time, it is read and waited for, so
   * the first query already goes out narrowed; after that the one held is
   * answered at once, and checked again in the background once it is older
   * than the maximum age. `null` while none could be read.
   */
  async load(
    key: string,
    describe: Describe,
  ): Promise<QueryModelDescriptor | null> {
    let entry = this.entries.get(key);
    if (!entry) {
      entry = { describe, descriptor: null, checkedAt: null, inflight: null };
      this.entries.set(key, entry);
    }
    if (entry.checkedAt === null) await this.check(key, entry);
    else void this.revalidate(key);
    return entry.descriptor;
  }

  /**
   * Checks a source's descriptor again when it is older than the maximum
   * age, or at once when `force`d. A check already in flight is joined,
   * never doubled.
   */
  revalidate(key: string, force = false): Promise<void> {
    const entry = this.entries.get(key);
    if (!entry) return Promise.resolve();
    if (!force && !this.stale(entry))
      return entry.inflight ?? Promise.resolve();
    return this.check(key, entry);
  }

  /** Every source whose descriptor is older than the maximum age, checked again. */
  revalidateStale(): void {
    for (const key of this.entries.keys()) void this.revalidate(key);
  }

  /**
   * Has every source asked again at its next opening, which waits for the
   * answer as a first one does: a read that failed was refused to whoever
   * was asking then, and one on its way is theirs, so neither answers for
   * the next caller. What is held stays, and is kept where nothing changed.
   */
  askAgain(): void {
    for (const [key, entry] of this.entries)
      this.entries.set(key, { ...entry, checkedAt: null, inflight: null });
  }

  private stale(entry: Entry): boolean {
    if (entry.checkedAt === null) return true;
    const maxAge = this.options.maxAge ?? DESCRIPTOR_MAX_AGE_MS;
    return this.options.now() - entry.checkedAt >= maxAge;
  }

  /**
   * One check in flight per source. The check is registered before it can
   * settle and let go only once it has: `finally` runs a turn after the
   * read settles, never before `inflight` is set. A source whose `describe`
   * throws before it hands back a promise settles the read at once, and
   * with the clean-up inside the read that ran first and left the settled
   * check registered for good, so no later check ever asked again (#5563).
   */
  private check(key: string, entry: Entry): Promise<void> {
    if (entry.inflight) return entry.inflight;
    const checking = this.read(key, entry).finally(() => {
      entry.checkedAt = this.options.now();
      entry.inflight = null;
    });
    entry.inflight = checking;
    return checking;
  }

  /**
   * Asks the source once, and takes what it answers. A failure — a
   * rejection, or a throw before any promise — keeps what is held.
   */
  private async read(key: string, entry: Entry): Promise<void> {
    try {
      const answer = await entry.describe(entry.descriptor?.version);
      // Asked for an earlier caller (`askAgain`): the source is asked again.
      if (this.entries.get(key) !== entry) return;
      if (answer.notModified) return;
      const before = entry.descriptor?.version;
      entry.descriptor = answer.descriptor;
      if (answer.descriptor.version !== before)
        this.options.changed?.(key, answer.descriptor);
    } catch (error) {
      if (this.entries.get(key) === entry) this.options.failed?.(key, error);
    }
  }
}
