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
  isSystemScope,
  type ViewInstance,
  type ViewPreferences,
} from '../model/index.js';
import {
  localStorageSnapshot,
  type LocalStorageSnapshotOptions,
} from './localStorageSnapshot.js';
import {
  checkSeeds,
  configRefusal,
  definitionRefusal,
  preferencesRefusal,
  titleRefusal,
  unservedRefusal,
} from './memoryViewRules.js';
import {
  MemoryViewStore,
  type MemorySnapshot,
  type MemoryState,
  type MemoryViewStoreOptions,
} from './MemoryViewStore.js';
import type { ViewStore } from './ViewStore.js';

const BUNDLE_FORMAT = 'wow-view-bundle/1';
const VALID_SCOPES = new Set(['personal', 'shared', 'system']);

/** Options for {@link localViewStore} (Tier 1 `localStorage` view store). */
export interface LocalViewStoreOptions
  extends
    Omit<MemoryViewStoreOptions, 'snapshot' | 'local'>,
    LocalStorageSnapshotOptions {
  /**
   * Whether `exportBundle()` and `importBundle()` are enabled for sharing
   * views as JSON files between users or environments (`true` by default).
   */
  readonly portable?: boolean;
  /**
   * Initial views seeded only when the namespace has no persisted state yet.
   * Once any view or preference is written to storage, subsequent reloads read
   * the stored snapshot and ignore `seed`, so system views added or updated in
   * later releases do not reach browsers that already have saved state.
   */
  readonly seed?: readonly ViewInstance[];
}

/** Options for {@link LocalViewStore.importBundle}. */
export interface ViewBundleImportOptions {
  /** `'merge'` keeps existing ids and adds new ones; `'replace'` replaces all stored views. */
  readonly mode?: 'merge' | 'replace';
}

/** Result of {@link LocalViewStore.importBundle}. */
export interface ViewBundleImportResult {
  readonly imported: number;
  readonly skipped: number;
  readonly replaced: boolean;
}

/**
 * Tier 1 browser-persisted `ViewStore` with optional JSON bundle import/export
 * (`exportBundle` / `importBundle`) for zero-backend sharing.
 */
export interface LocalViewStore extends ViewStore {
  /** Namespace key isolating this store's `localStorage` document. */
  readonly namespace: string;
  /** Exports all persisted views and preferences as a portable JSON bundle. */
  exportBundle(): string;
  /** Imports views and preferences from a JSON bundle produced by `exportBundle()`. */
  importBundle(
    json: string,
    options?: ViewBundleImportOptions,
  ): ViewBundleImportResult;
  /** Unsubscribes storage listeners held by this store. */
  dispose(): void;
}

interface ViewBundleDocument {
  readonly format: typeof BUNDLE_FORMAT;
  readonly namespace: string;
  readonly exportedAt: string;
  readonly instances: ViewInstance[];
  readonly preferences: Record<string, ViewPreferences>;
}

/**
 * Creates a Tier 1 `localStorage`-backed {@link LocalViewStore} scoped to
 * `namespace`, seeding initial views only when storage is empty and offering
 * portable JSON `exportBundle()` / `importBundle()`.
 *
 * Once any view or preference is saved to storage, later reloads read the
 * persisted snapshot and ignore `seed`, so system views added or changed in
 * later releases do not reach browsers that already have saved state.
 */
export function localViewStore(
  namespace: string,
  options: LocalViewStoreOptions = {},
): LocalViewStore {
  const cleanNamespace = namespace.trim();
  if (cleanNamespace === '') {
    throw new Error('localViewStore requires a non-empty namespace.');
  }
  const {
    portable = true,
    seed,
    instances,
    storage,
    events,
    ...rest
  } = options;
  const storageKey = `wow.views:${cleanNamespace}`;
  const baseSnapshot = localStorageSnapshot(storageKey, { storage, events });
  const listeners = new Set<() => void>();
  const snapshot: MemorySnapshot = {
    load: () => baseSnapshot.load(),
    save: state => baseSnapshot.save(state),
    subscribe: listener => {
      listeners.add(listener);
      const stop = baseSnapshot.subscribe?.(listener);
      return () => {
        listeners.delete(listener);
        stop?.();
      };
    },
  };
  const initialInstances = instances ?? (seed ? [...seed] : undefined);
  const store = new MemoryViewStore({
    ...rest,
    local: true,
    snapshot,
    ...(initialInstances ? { instances: initialInstances } : {}),
  });

  const currentState = (): MemoryState => {
    const persisted = baseSnapshot.load();
    if (persisted) return persisted;
    return {
      instances: initialInstances ? [...initialInstances] : [],
      preferences: rest.preferences ? { ...rest.preferences } : {},
    };
  };

  const notifyReload = () => {
    for (const listener of listeners) listener();
  };

  const requirePortable = () => {
    if (!portable) {
      throw new Error(
        `LocalViewStore "${cleanNamespace}" is not configured as portable.`,
      );
    }
  };

  return {
    namespace: cleanNamespace,
    local: true,
    ...(store.permissions
      ? { permissions: definitionId => store.permissions!(definitionId) }
      : {}),
    list: (definitionId, readOptions) => store.list(definitionId, readOptions),
    get: (id, readOptions) => store.get(id, readOptions),
    create: (input, writeOptions) => store.create(input, writeOptions),
    save: (id, config, revision, writeOptions) =>
      store.save(id, config, revision, writeOptions),
    rename: (id, title, revision, writeOptions) =>
      store.rename(id, title, revision, writeOptions),
    changeAudience: (id, audience, revision, writeOptions) =>
      store.changeAudience(id, audience, revision, writeOptions),
    delete: (id, revision, writeOptions) =>
      store.delete(id, revision, writeOptions),
    getPreferences: (definitionId, readOptions) =>
      store.getPreferences(definitionId, readOptions),
    setPreferences: (definitionId, preferences, writeOptions) =>
      store.setPreferences(definitionId, preferences, writeOptions),
    exportBundle(): string {
      requirePortable();
      const state = currentState();
      const doc: ViewBundleDocument = {
        format: BUNDLE_FORMAT,
        namespace: cleanNamespace,
        exportedAt: new Date().toISOString(),
        instances: state.instances,
        preferences: state.preferences,
      };
      return JSON.stringify(doc, null, 2);
    },
    importBundle(
      json: string,
      importOptions: ViewBundleImportOptions = {},
    ): ViewBundleImportResult {
      requirePortable();
      const mode = importOptions.mode ?? 'merge';
      const parsed = parseBundle(json);
      const existing = currentState();
      if (mode === 'replace') {
        baseSnapshot.save({
          instances: [...parsed.instances],
          preferences: { ...parsed.preferences },
        });
        notifyReload();
        return {
          imported: parsed.instances.length,
          skipped: 0,
          replaced: true,
        };
      }
      const heldIds = new Set(existing.instances.map(item => item.id));
      const added: ViewInstance[] = [];
      let skipped = 0;
      for (const instance of parsed.instances) {
        if (heldIds.has(instance.id)) {
          skipped += 1;
        } else {
          heldIds.add(instance.id);
          added.push(instance);
        }
      }
      const nextPreferences: Record<string, ViewPreferences> = {
        ...parsed.preferences,
        ...existing.preferences,
      };
      baseSnapshot.save({
        instances: [...existing.instances, ...added],
        preferences: nextPreferences,
      });
      notifyReload();
      return {
        imported: added.length,
        skipped,
        replaced: false,
      };
    },
    dispose(): void {
      store.dispose();
    },
  };
}

function parseBundle(json: string): {
  instances: ViewInstance[];
  preferences: Record<string, ViewPreferences>;
} {
  const raw: unknown = JSON.parse(json);
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    throw new Error('Invalid view bundle: expected a JSON object.');
  }
  const doc = raw as Record<string, unknown>;
  if (doc.format !== BUNDLE_FORMAT) {
    throw new Error(
      `Unsupported view bundle format: expected "${BUNDLE_FORMAT}".`,
    );
  }
  if (!Array.isArray(doc.instances)) {
    throw new Error('Invalid view bundle: instances must be an array.');
  }
  const instances = doc.instances.filter(isViewInstance);
  if (instances.length !== doc.instances.length) {
    throw new Error(
      'Invalid view bundle: one or more instances are malformed.',
    );
  }
  const preferences = parseBundlePreferences(doc.preferences);
  for (const instance of instances) {
    const idRefused = isSystemScope(instance.scope)
      ? instance.id === '.' || instance.id === '..'
        ? new Error(`Invalid view bundle: invalid system id "${instance.id}".`)
        : undefined
      : unservedRefusal(instance.id);
    const refused =
      idRefused ??
      definitionRefusal(instance.definitionId) ??
      titleRefusal(instance.title) ??
      configRefusal(instance.config);
    if (refused) throw refused;
  }
  checkSeeds(instances, preferences);
  return { instances, preferences };
}

const isRecord = (v: unknown): v is Record<string, unknown> =>
  typeof v === 'object' && v !== null && !Array.isArray(v);

function parseBundlePreferences(raw: unknown): Record<string, ViewPreferences> {
  if (raw === undefined) return {};
  if (!isRecord(raw))
    throw new Error('Invalid view bundle: preferences must be an object.');
  for (const [definitionId, pref] of Object.entries(raw)) {
    if (!isViewPreferences(pref))
      throw new Error(
        'Invalid view bundle: one or more preferences are malformed.',
      );
    const refused = preferencesRefusal(definitionId, pref);
    if (refused) throw refused;
  }
  return raw as Record<string, ViewPreferences>;
}

function isViewInstance(value: unknown): value is ViewInstance {
  if (typeof value !== 'object' || value === null || Array.isArray(value))
    return false;
  const candidate = value as Record<string, unknown>;
  return (
    typeof candidate.id === 'string' &&
    candidate.id.trim() !== '' &&
    typeof candidate.definitionId === 'string' &&
    typeof candidate.title === 'string' &&
    typeof candidate.scope === 'string' &&
    VALID_SCOPES.has(candidate.scope) &&
    typeof candidate.revision === 'string' &&
    typeof candidate.config === 'object' &&
    candidate.config !== null &&
    !Array.isArray(candidate.config)
  );
}

function isViewPreferences(v: unknown): v is ViewPreferences {
  return (
    isRecord(v) &&
    typeof v.revision === 'string' &&
    Array.isArray(v.order) &&
    v.order.every(id => typeof id === 'string') &&
    (v.defaultInstanceId === null || typeof v.defaultInstanceId === 'string') &&
    (v.autoRun === undefined || typeof v.autoRun === 'boolean') &&
    (v.lastTabs === undefined ||
      (isRecord(v.lastTabs) &&
        Object.values(v.lastTabs).every(tab => typeof tab === 'string')))
  );
}
