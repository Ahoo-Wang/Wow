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
  DatasetActionsClient,
  DatasetClient,
  type DatasetEntry,
  type WowClientOptions,
} from '@ahoo-wang/wow-client';
import {
  isMaskedField,
  type Issue,
  type RuntimeLimits,
  type ViewInstance,
} from '../../model/index.js';
import type { FieldKindRegistry } from '../../filter/index.js';
import {
  DatasetResources,
  type DatasetCatalog,
  type DatasetDirectoryEntry,
  type DatasetOverrides,
  type DatasetRefresh,
  type DatasetResource,
  type DatasetWordingStore,
} from '../../runtime/datasetResources.js';
import type { DefineDatasetSpec } from '../../runtime/define/defineDataset.js';
import type { ViewResource } from '../../runtime/viewEngineOptions.js';
import { ViewEngine, type RuntimeEnvironment } from '../../runtime/index.js';
import {
  probeRemoteViewStoreCapabilities,
  viewPermissionsFromCapabilities,
  type CapabilityAwareViewStore,
  type ViewStoreCapabilitiesSnapshot,
} from '../../runtime/viewStoreCapabilities.js';
import { ephemeralViewStore } from '../../store/ephemeralViewStore.js';
import type { LocalStorageSnapshotOptions } from '../../store/localStorageSnapshot.js';
import {
  localViewStore,
  type LocalViewStore,
} from '../../store/localViewStore.js';
import type {
  ReadOptions,
  ViewPermissions,
  ViewStore,
} from '../../store/ViewStore.js';
import type { ViewBinding } from './bindings.js';
import {
  buildAutoStateDetail,
  type AutoStateTarget,
} from './AutoStateDetail.js';
import type { EntityBinding } from './entityBindings.js';

/** Storage tier resolved for a {@link WowViewApp}. */
export type WowViewStoreTier = 'ephemeral' | 'local' | 'remote';

/** Declarative store configuration accepted by {@link createWowViewApp}. */
export type WowViewAppStoreOption =
  | 'ephemeral'
  | 'local'
  | 'auto'
  | {
      readonly kind: 'ephemeral';
      readonly seed?: readonly ViewInstance[];
    }
  | {
      readonly kind: 'local';
      readonly namespace?: string;
      readonly portable?: boolean;
      readonly seed?: readonly ViewInstance[];
      readonly storage?: LocalStorageSnapshotOptions['storage'];
      readonly events?: LocalStorageSnapshotOptions['events'];
    }
  | {
      readonly kind: 'auto';
      readonly remote?: CapabilityAwareViewStore;
      readonly namespace?: string;
      readonly portable?: boolean;
      readonly fallback?: 'local' | 'ephemeral';
      readonly storage?: LocalStorageSnapshotOptions['storage'];
      readonly events?: LocalStorageSnapshotOptions['events'];
    }
  | CapabilityAwareViewStore;

/** Dataset discovery options for {@link createWowViewApp}. */
export interface WowViewAppDatasetsOptions {
  /** Optional discovery tag filter (`GET /wow/dataset?tag=<tag>`). */
  readonly tag?: string;
  /** Optional wording store (`WowDatasetWordings`). */
  readonly wordings?: DatasetWordingStore;
  /**
   * Optional shared enum value labels (and tones) applied across discovered
   * datasets in place without changing column order (`DefineDatasetSpec.valueLabels`).
   */
  readonly valueLabels?: DefineDatasetSpec['valueLabels'];
  /** Optional code overrides per dataset entry. */
  overrides?(entry: DatasetDirectoryEntry): DatasetOverrides | undefined;
  /** Optional additional catalogs beside the primary fetcher's `/wow/dataset`. */
  readonly extraCatalogs?: readonly DatasetCatalog[];
  /** Optional route template for discovered datasets (`(dataset, instanceId) => path`). */
  route?(dataset: DatasetResource, instanceId: string | null): string;
}

/**
 * Options for {@link createWowViewApp}: one-stop L2 factory wiring a
 * `ViewEngine`, dataset directory discovery, tiered `ViewStore` with automatic
 * `GET /view-store/capabilities` probe/fallback, and entity-level bindings.
 */
export interface WowViewAppOptions {
  /** Shared HTTP fetcher for datasets, actions, and optional view-store probing. */
  readonly fetcher: NonNullable<WowClientOptions['fetcher']>;
  /** Optional gateway / BFF base path prefix. */
  readonly basePath?: string;
  /** Static code-declared resources (aggregates, boards, etc.). */
  readonly resources?: readonly ViewResource[];
  /** Enable runtime dataset discovery via `GET /wow/dataset`. */
  readonly datasets?: boolean | WowViewAppDatasetsOptions;
  /** View persistence tier or store instance; defaults to `'local'`. */
  readonly store?: WowViewAppStoreOption;
  /** Entity-level bindings (`bindEntity`) shared across all datasets and dashboards. */
  readonly entities?: readonly EntityBinding[];
  /** Per-definition bindings (`bind`) merged alongside dataset auto-bindings. */
  readonly bindings?: readonly ViewBinding[];
  /** Optional caller/tenant namespace suffix isolating local storage & cache keys. */
  readonly callerKey?: string;
  readonly environment?: RuntimeEnvironment;
  readonly limits?: Partial<RuntimeLimits>;
  readonly kinds?: FieldKindRegistry;
  text?(key: string): string | undefined;
  onIssue?(issue: Issue): void;
}

/** Result of {@link WowViewApp.ready}. */
export interface WowViewAppReady {
  readonly storeTier: WowViewStoreTier;
  readonly capabilities: ViewStoreCapabilitiesSnapshot | null;
  readonly datasets: readonly DatasetResource[];
}

/**
 * Assembled L2 view application returned by {@link createWowViewApp}, ready to
 * hand directly to `<ViewHost app={app} />`.
 */
export interface WowViewApp {
  readonly engine: ViewEngine;
  readonly datasetClient: DatasetClient;
  readonly actionsClient: DatasetActionsClient;
  readonly datasets: DatasetResources | null;
  readonly entities: readonly EntityBinding[];
  readonly bindings: readonly ViewBinding[];
  /**
   * Tells `listener` each time `bindings` changes — a refresh of the
   * datasets, by `ready`, `refreshDatasets` or the dataset switcher, derived
   * a route or a detail for one — so a host that drew them earlier reads
   * them again (`ViewHost`). Answers the way to stop.
   */
  subscribeBindings?(listener: () => void): () => void;
  readonly callerKey?: string;
  /** Probes remote capabilities (when configured) and refreshes discovered datasets. */
  ready(options?: ReadOptions): Promise<WowViewAppReady>;
  /** Refreshes the dataset directory on demand. */
  refreshDatasets(options?: ReadOptions): Promise<DatasetRefresh>;
  /** Disposes the engine and any local storage listeners. */
  dispose(): void;
}

/**
 * One-stop L2 application factory: replaces manual
 * `ViewEngine` + `DatasetClient` + `DatasetResources` + `ViewStore` +
 * `DatasetActionsClient` glue with a single declarative call.
 */
export function createWowViewApp(options: WowViewAppOptions): WowViewApp {
  const clientOptions: WowClientOptions = {
    fetcher: options.fetcher,
    ...(options.basePath === undefined ? {} : { basePath: options.basePath }),
  };
  const datasetClient = new DatasetClient(clientOptions);
  const actionsClient = new DatasetActionsClient(clientOptions);
  const entities = Object.freeze([...(options.entities ?? [])]);
  const explicitBindings = [...(options.bindings ?? [])];
  const entriesById = new Map<string, DatasetEntry>();

  const storeHolder = createStoreHolder(options);

  const engine = new ViewEngine({
    resources: options.resources ?? [],
    store: storeHolder.facade,
    ...(options.environment ? { environment: options.environment } : {}),
    ...(options.limits ? { limits: options.limits } : {}),
    ...(options.kinds ? { kinds: options.kinds } : {}),
    ...(options.text ? { text: options.text } : {}),
    ...(options.onIssue ? { onIssue: options.onIssue } : {}),
  });

  const datasetConfig: WowViewAppDatasetsOptions | null =
    options.datasets === true
      ? {}
      : options.datasets && typeof options.datasets === 'object'
        ? options.datasets
        : null;

  const bindingListeners = new Set<() => void>();
  const datasets = datasetConfig
    ? new DatasetResources(engine, {
        // Whoever refreshed — `ready`, the switcher — the bindings follow
        // what the datasets now are (#9948).
        onRefreshed: refreshed => rebuildBindings(refreshed.datasets),
        catalogs: [
          primaryDatasetCatalog(datasetClient, datasetConfig, entriesById),
          ...(datasetConfig.extraCatalogs ?? []),
        ],
      })
    : null;

  let dynamicBindings: ViewBinding[] = [...explicitBindings];
  let readyPromise: Promise<WowViewAppReady> | null = null;

  const rebuildBindings = (served: readonly DatasetResource[]) => {
    const entityMap = new Map(
      entities.map(entity => [entity.entityKey, entity]),
    );
    const explicitIds = new Set(explicitBindings.map(b => b.definitionId));
    const derived: ViewBinding[] = [];
    for (const resource of served) {
      if (explicitIds.has(resource.id)) continue;
      const entry = entriesById.get(resource.id);
      const definition = engine.definitions.get(resource.id);
      const autoTargets: AutoStateTarget[] = [];
      if (entry?.actionsPath && definition?.kind === 'data') {
        for (const field of definition.fields) {
          // Asked here as registered, and again as the open view runs on it.
          if (!field.reference || isMaskedField(field, definition.access))
            continue;
          const entityKey = `${field.reference.contextName}.${field.reference.aggregateName}`;
          const bound = entityMap.get(entityKey);
          if (bound?.detail === 'auto-state') {
            autoTargets.push({
              entryOrPath: entry,
              field: field.name,
              label: field.label,
              ...(field.reference.tenantField
                ? { tenantField: field.reference.tenantField }
                : {}),
            });
          }
        }
      }
      const route = datasetConfig?.route;
      if (route || autoTargets.length > 0) {
        derived.push({
          definitionId: resource.id,
          ...(route ? { route: id => route(resource, id) } : {}),
          ...(autoTargets.length > 0
            ? { detail: buildAutoStateDetail(actionsClient, autoTargets) }
            : {}),
        });
      }
    }
    dynamicBindings = [...derived, ...explicitBindings];
    for (const listener of [...bindingListeners]) listener();
  };

  const refreshDatasets = async (
    readOptions: ReadOptions = {},
  ): Promise<DatasetRefresh> => {
    if (!datasets) return { datasets: [], duplicates: [] };
    return datasets.refresh(readOptions);
  };

  const ready = (readOptions: ReadOptions = {}): Promise<WowViewAppReady> => {
    if (readyPromise) return readyPromise;
    readyPromise = (async () => {
      const resolved = await storeHolder.resolve(readOptions);
      const refreshed = await refreshDatasets(readOptions);
      return {
        storeTier: resolved.tier,
        capabilities: resolved.capabilities,
        datasets: refreshed.datasets,
      };
    })();
    return readyPromise;
  };

  return {
    engine,
    datasetClient,
    actionsClient,
    datasets,
    entities,
    get bindings() {
      return dynamicBindings;
    },
    subscribeBindings(listener) {
      bindingListeners.add(listener);
      return () => bindingListeners.delete(listener);
    },
    ...(options.callerKey === undefined
      ? {}
      : { callerKey: options.callerKey }),
    ready,
    refreshDatasets,
    dispose() {
      engine.dispose();
      storeHolder.dispose();
    },
  };
}

function primaryDatasetCatalog(
  client: DatasetClient,
  config: WowViewAppDatasetsOptions,
  entriesById: Map<string, DatasetEntry>,
): DatasetCatalog {
  return {
    async list(readOptions) {
      const result = await client.list({
        ...(config.tag === undefined ? {} : { tag: config.tag }),
        ...(readOptions?.signal === undefined
          ? {}
          : { signal: readOptions.signal }),
      });
      entriesById.clear();
      for (const entry of result.datasets) {
        entriesById.set(`${entry.context}.${entry.dataset}`, entry);
      }
      return result.datasets.map(entry => ({
        context: entry.context,
        dataset: entry.dataset,
        ...(entry.title ? { title: entry.title } : {}),
        ...(entry.description ? { description: entry.description } : {}),
        ...(entry.tags && entry.tags.length > 0 ? { tags: entry.tags } : {}),
        ...(entry.version ? { version: entry.version } : {}),
      }));
    },
    source(entry) {
      const full = entriesById.get(`${entry.context}.${entry.dataset}`);
      return full
        ? client.fromEntry(full)
        : client.dataset(entry.context, entry.dataset);
    },
    ...(config.overrides || config.valueLabels
      ? {
          overrides(
            entry: DatasetDirectoryEntry,
          ): DatasetOverrides | undefined {
            const perDataset = config.overrides?.(entry);
            if (!config.valueLabels) return perDataset;
            if (!perDataset) return { valueLabels: config.valueLabels };
            return {
              ...perDataset,
              valueLabels: {
                ...config.valueLabels,
                ...perDataset.valueLabels,
              },
            };
          },
        }
      : {}),
    ...(config.wordings ? { wordings: config.wordings } : {}),
  };
}

function isViewStore(value: unknown): value is CapabilityAwareViewStore {
  return (
    typeof value === 'object' &&
    value !== null &&
    typeof (value as ViewStore).list === 'function' &&
    typeof (value as ViewStore).get === 'function'
  );
}

interface StoreHolder {
  facade: ViewStore;
  resolve(options: ReadOptions): Promise<{
    tier: WowViewStoreTier;
    capabilities: ViewStoreCapabilitiesSnapshot | null;
  }>;
  dispose(): void;
}

function createStoreHolder(options: WowViewAppOptions): StoreHolder {
  const namespace = options.callerKey
    ? `wow-app:${options.callerKey}`
    : 'wow-app:default';
  const spec = options.store ?? 'local';
  const disposables: (() => void)[] = [];

  const makeLocal = (
    ns = namespace,
    portable = true,
    seed?: readonly ViewInstance[],
    storage?: LocalStorageSnapshotOptions['storage'],
    events?: LocalStorageSnapshotOptions['events'],
  ): LocalViewStore => {
    const local = localViewStore(ns, {
      portable,
      ...(seed ? { seed } : {}),
      ...(storage ? { storage } : {}),
      ...(events === undefined ? {} : { events }),
    });
    disposables.push(() => local.dispose());
    return local;
  };

  let active: ViewStore;
  let activePermissions:
    ((definitionId: string) => ViewPermissions) | undefined;
  let tier: WowViewStoreTier = 'local';
  let probeRemote: CapabilityAwareViewStore | null = null;
  let shouldProbeHttp = false;
  let fallbackKind: 'local' | 'ephemeral' = 'local';
  let localFactory = () => makeLocal();

  if (spec === 'ephemeral') {
    active = ephemeralViewStore();
    tier = 'ephemeral';
  } else if (spec === 'local') {
    active = makeLocal();
    tier = 'local';
  } else if (spec === 'auto') {
    active = makeLocal();
    tier = 'local';
    shouldProbeHttp = true;
  } else if (isViewStore(spec)) {
    active = spec;
    tier = spec.local ? 'local' : 'remote';
    if (typeof spec.capabilities === 'function') probeRemote = spec;
  } else if (spec.kind === 'ephemeral') {
    active = ephemeralViewStore({ seed: spec.seed });
    tier = 'ephemeral';
  } else if (spec.kind === 'local') {
    active = makeLocal(
      spec.namespace ?? namespace,
      spec.portable ?? true,
      spec.seed,
      spec.storage,
      spec.events,
    );
    tier = 'local';
  } else {
    fallbackKind = spec.fallback ?? 'local';
    localFactory = () =>
      makeLocal(
        spec.namespace ?? namespace,
        spec.portable ?? true,
        undefined,
        spec.storage,
        spec.events,
      );
    active =
      fallbackKind === 'ephemeral' ? ephemeralViewStore() : localFactory();
    tier = fallbackKind;
    probeRemote = spec.remote ?? null;
    shouldProbeHttp = spec.remote === undefined;
  }

  const facade: ViewStore = {
    get local() {
      return active.local;
    },
    permissions(definitionId) {
      if (activePermissions) return activePermissions(definitionId);
      return (
        active.permissions?.(definitionId) ?? {
          createPersonal: true,
          createShared: true,
          reorder: true,
          setDefault: true,
          editSystem: false,
          editDatasetWording: false,
          instance: () => ({
            save: true,
            rename: true,
            delete: true,
            changeAudience: true,
          }),
        }
      );
    },
    list: (definitionId, readOptions) => active.list(definitionId, readOptions),
    get: (id, readOptions) => active.get(id, readOptions),
    create: (input, writeOptions) => active.create(input, writeOptions),
    save: (id, config, revision, writeOptions) =>
      active.save(id, config, revision, writeOptions),
    rename: (id, title, revision, writeOptions) =>
      active.rename(id, title, revision, writeOptions),
    changeAudience: (id, audience, revision, writeOptions) =>
      active.changeAudience
        ? active.changeAudience(id, audience, revision, writeOptions)
        : Promise.reject(new Error('Store does not support changeAudience.')),
    delete: (id, revision, writeOptions) =>
      active.delete(id, revision, writeOptions),
    getPreferences: (definitionId, readOptions) =>
      active.getPreferences(definitionId, readOptions),
    setPreferences: (definitionId, preferences, writeOptions) =>
      active.setPreferences(definitionId, preferences, writeOptions),
  };

  return {
    facade,
    async resolve(readOptions) {
      if (!probeRemote && !shouldProbeHttp) {
        return { tier, capabilities: null };
      }
      const capabilities = probeRemote?.capabilities
        ? await probeRemote.capabilities(readOptions)
        : await probeRemoteViewStoreCapabilities(
            options.fetcher,
            options.basePath,
            readOptions,
          );
      if (capabilities.available && probeRemote) {
        active = probeRemote;
        activePermissions = () => viewPermissionsFromCapabilities(capabilities);
        tier = 'remote';
        return { tier, capabilities };
      }
      // 404 / 501 / available:false -> clean fallback to local or ephemeral store
      if (tier === 'remote') {
        active =
          fallbackKind === 'ephemeral' ? ephemeralViewStore() : localFactory();
        tier = fallbackKind;
      }
      return { tier, capabilities };
    },
    dispose() {
      for (const stop of disposables) stop();
    },
  };
}
