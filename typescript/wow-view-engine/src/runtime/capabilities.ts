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

/**
 * What each source admits, as one engine holds it (capabilities.md 3, 6):
 * the descriptor cache, the definitions narrowed to it, the limits it says,
 * and when to check it again.
 */

import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import type {
  DataViewDefinition,
  Issue,
  RuntimeLimits,
  ViewDefinition,
  ViewInstance,
} from '../model/index.js';
import {
  isPlainObject,
  issue,
  type FieldKindRegistry,
} from '../filter/index.js';
import { isOwnedPanel, panelsOf } from '../dashboard/index.js';
import {
  DESCRIBE_DEADLINE_MS,
  DescriptorCache,
  narrowDefinition,
  sourceLimits,
  withFormerNames,
  type Describe,
  type NarrowedDefinition,
} from '../capabilities/index.js';
import type { RuntimeEnvironment } from './environment.js';
import { ExactNumberFields } from './exactNumbers.js';
import type { RecordSource } from './source.js';
import { ViewCommandError } from './write.js';

/** What the capabilities read from the engine that owns them. */
interface CapabilityHost {
  readonly kinds: FieldKindRegistry;
  /** The host's own limits, as it gave them; the source budgets may be left out. */
  readonly limits: Partial<RuntimeLimits> | undefined;
  readonly environment: RuntimeEnvironment;
  resolveSource(key: string): RecordSource;
  /** A definition as the application declared it, by id. */
  declared(id: string): ViewDefinition | undefined;
  /** A finding with nobody to reject: `onIssue`. */
  report(found: Issue): void;
}

/** A definition and the limits a runtime over it runs under. */
interface EffectiveDefinition {
  definition: DataViewDefinition;
  limits: RuntimeLimits;
}

export class SourceCapabilities {
  /**
   * The limits of a source with no descriptor: the host's over the
   * defaults, as every source ran under before descriptors.
   */
  readonly fallback: RuntimeLimits;
  private readonly host: CapabilityHost;
  private readonly cache: DescriptorCache;
  /**
   * Each definition narrowed to the version it was narrowed against, with
   * the definition it narrowed: one registered again (`ViewEngine.register`)
   * is narrowed afresh, even against a descriptor already held.
   */
  private readonly narrowed = new Map<
    string,
    {
      version: string;
      definition: DataViewDefinition;
      result: NarrowedDefinition;
    }
  >();
  /**
   * The names each definition's fields had before (`withFormerNames`), by its
   * id. Kept where the source is replaced: what is open still names them so.
   */
  private readonly formerNames = new Map<string, Map<string, string>>();
  private readonly limitsBySource = new Map<
    string,
    { version: string; limits: RuntimeLimits }
  >();
  /** Stops listening for the page coming back; `null` while nothing listens. */
  private stopListening: (() => void) | null = null;
  /** Whoever is asking: another object once `forgetCaller` was called. */
  private asking: object = {};
  /** Who runs on each source, told when its descriptor changes. */
  private readonly watchers = new Map<string, Set<() => void>>();
  /** The `number` fields each source reads exactly (#9015). */
  private readonly exact = new ExactNumberFields();

  constructor(host: CapabilityHost) {
    this.host = host;
    this.fallback = sourceLimits(host.limits, null);
    this.cache = new DescriptorCache({
      now: () => host.environment.now().getTime(),
      // Nobody is shown this: the views run on the definition as they did
      // before descriptors, and only a query the source really refuses says
      // anything on screen (capabilities.md 6「取不到时」).
      failed: source =>
        host.report(
          issue('capability.descriptor.unavailable', [], { source }, 'note'),
        ),
      // A view open over the source takes the new narrowing at once
      // (capabilities.md 6「版本变了」): one made before the first read
      // (`create`) is narrowed here for the first time. A throwing watcher is
      // isolated so remaining runtimes still narrow and `DescriptorCache.read`
      // does not report a valid descriptor as unavailable (#9896).
      changed: source => {
        for (const listener of [...(this.watchers.get(source) ?? [])]) {
          try {
            listener();
          } catch (error) {
            queueMicrotask(() => {
              throw error;
            });
          }
        }
      },
    });
  }

  /**
   * Reads the descriptor of every source the instance's view runs on, the
   * first time a view over it opens, so its first query already goes out
   * narrowed; later openings answer at once and check a stale descriptor
   * in the background. A board's saved views are read as each panel
   * resolves (`prepare`); the views it owns are read here.
   */
  async prepareFor(instance: ViewInstance): Promise<void> {
    const definition = this.host.declared(instance.definitionId);
    if (!definition) return;
    if (definition.kind === 'data') return this.prepare(definition);
    const config = instance.config;
    if (config.kind !== 'dashboard') return;
    // A stored board's panels are data: an `owned` that is no object names
    // no definition, and is refused by admission, not read here (#9068).
    const owned = panelsOf(config)
      .filter(isOwnedPanel)
      .filter(panel => isPlainObject(panel.owned))
      .map(panel => this.host.declared(panel.owned.definitionId))
      .filter(entry => entry !== undefined);
    await Promise.all(owned.map(entry => this.prepare(entry)));
  }

  /**
   * Reads one definition's source descriptor; see `prepareFor`. Waited for
   * no longer than `DESCRIBE_DEADLINE_MS`: past it the view opens on the
   * definition as declared, as it does when the read fails, and the read
   * still in flight narrows it when it lands (`changed`).
   */
  async prepare(definition: ViewDefinition): Promise<void> {
    if (definition.kind !== 'data') return;
    const { source } = definition;
    const describe = this.describer(source);
    if (!describe) return;
    const { environment } = this.host;
    let timer: unknown;
    const late = new Promise<void>(resolve => {
      timer = environment.setTimeout(() => {
        this.host.report(
          issue('capability.descriptor.unavailable', [], { source }, 'note'),
        );
        resolve();
      }, DESCRIBE_DEADLINE_MS);
    });
    try {
      await Promise.race([this.cache.load(source, describe), late]);
    } finally {
      environment.clearTimeout(timer);
    }
  }

  /** Asks each source again at its next opening: another caller is asking. */
  forgetCaller(): void {
    this.asking = {};
    this.cache.askAgain();
  }

  /**
   * Forgets what was read and narrowed for `source`, because the host
   * replaced the source object under that key or unregistered it. Views
   * already open keep running on the source and definition they were built
   * with, so they stop following future descriptors under this key.
   */
  dropSource(source: string): void {
    this.cache.drop(source);
    this.limitsBySource.delete(source);
    for (const [id, entry] of this.narrowed)
      if (entry.definition.source === source) this.narrowed.delete(id);
    this.watchers.delete(source);
    if (this.watchers.size === 0) this.stopListening?.();
  }

  /**
   * Starts reading a source's descriptor without waiting, for a view made
   * from nothing (`create`), which cannot wait: it runs on what is held,
   * and the next view over the source on what this read brings.
   */
  warm(definition: ViewDefinition): void {
    void this.prepare(definition);
  }

  /**
   * Tells `listener` whenever the descriptor of `source` is first read or
   * changes version. Returns the way to stop.
   */
  watch(source: string, listener: () => void): () => void {
    let listeners = this.watchers.get(source);
    if (!listeners) {
      listeners = new Set();
      this.watchers.set(source, listeners);
    }
    listeners.add(listener);
    this.listen();
    return () => {
      listeners.delete(listener);
      if (listeners.size === 0 && this.watchers.get(source) === listeners)
        this.watchers.delete(source);
      if (this.watchers.size === 0) this.stopListening?.();
    };
  }

  /**
   * Coming back to the page is one of the moments to check again (the cache
   * skips a descriptor younger than its maximum age), and it matters while
   * a view is open to be narrowed: the next one to open checks a stale
   * descriptor itself. So the page is listened to from the first watcher to
   * the last, not from construction to `dispose`: an engine React set up,
   * cleaned up and set up again (StrictMode) listens again with the first
   * view opened after it, where one subscription made once was gone for
   * good (#5562), and an engine React built twice and kept once leaves no
   * listener behind from the other.
   */
  private listen(): void {
    if (this.stopListening) return;
    const visibility = this.host.environment.visibility;
    const stop = visibility.subscribe(() => {
      if (visibility.isVisible()) this.cache.revalidateStale();
    });
    this.stopListening = () => {
      stop();
      this.stopListening = null;
    };
  }

  /** Checks a source's descriptor again when it is stale: a press of refresh. */
  revalidate(source: string): void {
    void this.cache.revalidate(source);
  }

  /**
   * Checks a source's descriptor again at once, because the source refused
   * a query for a capability the descriptor admitted (capabilities.md 7,
   * C5). A new version narrows every view over the source through `watch`;
   * the same version means the descriptor and the service's admission
   * disagree — the service's defect — and it is told to `onIssue` as an
   * error, beside the rejection the view already says. Resolves whether the
   * version changed.
   */
  async recheck(source: string, code: string | undefined): Promise<boolean> {
    const before = this.cache.current(source)?.version;
    if (before === undefined) return false;
    const { asking } = this;
    await this.cache.revalidate(source, true);
    // The answer was an earlier caller's and is dropped; nothing disagrees.
    if (this.asking !== asking) return false;
    const after = this.cache.current(source)?.version;
    if (after !== before) return true;
    this.host.report(
      issue('capability.descriptor.disagrees', [], {
        source,
        code: code ?? '',
        version: before,
      }),
    );
    return false;
  }

  /**
   * The definition a runtime over it runs on, and the limits: `inForce`.
   * Refused, as a definition failing admission is, when the descriptor
   * contradicts it (capabilities.md 4.6).
   */
  effective(definition: DataViewDefinition): EffectiveDefinition {
    const descriptor = this.cache.current(definition.source);
    if (!descriptor)
      return { definition: this.inForce(definition), limits: this.fallback };
    const { findings } = this.narrow(definition.id, definition, descriptor);
    const errors = findings.filter(found => found.severity === 'error');
    if (errors.length > 0)
      throw new ViewCommandError(
        issue('view.definition.invalid', [], {
          id: definition.id,
          issues: errors.length,
        }),
      );
    return {
      definition: this.inForce(definition),
      limits: this.limitsOf(definition.source, descriptor),
    };
  }

  /**
   * The definition narrowed to the descriptor held for its source, or as
   * declared while there is none. Also where the descriptor contradicts it,
   * which `effective` refuses: what it marks is marked all the same.
   */
  inForce(definition: DataViewDefinition): DataViewDefinition {
    const descriptor = this.cache.current(definition.source);
    return descriptor
      ? this.exactly(
          this.narrow(definition.id, definition, descriptor).definition,
          descriptor,
        )
      : this.exactly(definition, undefined);
  }

  /**
   * The definition with the `number` fields its source reads exactly
   * flagged (`ExactNumberFields`). A source the host cannot resolve fails
   * where it always has, when a view over it is built.
   */
  private exactly(
    definition: DataViewDefinition,
    descriptor: QueryModelDescriptor | undefined,
  ): DataViewDefinition {
    let source: RecordSource | null;
    try {
      source = this.host.resolveSource(definition.source);
    } catch {
      source = null;
    }
    return this.exact.of(definition, source, descriptor);
  }

  /** Lets the page go, whatever views a host left open without closing. */
  dispose(): void {
    this.stopListening?.();
  }

  /**
   * How to read a source's descriptor, or `null` without one. A key the
   * host cannot resolve is left to fail where it always has — when a view
   * over it is built — so a board's other panels are not taken down with it.
   */
  private describer(source: string): Describe | null {
    let resolved: RecordSource;
    try {
      resolved = this.host.resolveSource(source);
    } catch {
      return null;
    }
    if (!resolved.describe) return null;
    return previous => resolved.describe!(previous);
  }

  /**
   * Narrowed once per descriptor version, and what it found reported once
   * with it (capabilities.md 4.6). The definition narrowed is the declared
   * one, whatever copy the caller holds — a panel's may already be
   * narrowed against an older version.
   */
  private narrow(
    id: string,
    given: DataViewDefinition,
    descriptor: QueryModelDescriptor,
  ): NarrowedDefinition {
    const declared = this.host.declared(id);
    const definition = declared?.kind === 'data' ? declared : given;
    const held = this.narrowed.get(id);
    if (held?.version === descriptor.version && held.definition === definition)
      return held.result;
    const result = narrowDefinition(definition, descriptor, this.host.kinds);
    const former = this.formerNames.get(id) ?? new Map<string, string>();
    this.formerNames.set(id, former);
    result.definition = withFormerNames(definition, result.definition, former);
    this.narrowed.set(id, {
      version: descriptor.version,
      definition,
      result,
    });
    for (const found of result.findings)
      this.host.report({
        ...found,
        params: { ...found.params, definition: id },
      });
    return result;
  }

  private limitsOf(
    source: string,
    descriptor: QueryModelDescriptor,
  ): RuntimeLimits {
    const held = this.limitsBySource.get(source);
    if (held?.version === descriptor.version) return held.limits;
    const limits = sourceLimits(this.host.limits, descriptor);
    this.limitsBySource.set(source, { version: descriptor.version, limits });
    return limits;
  }
}
