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

import { DatasetClient, type WowClientOptions } from '@ahoo-wang/wow-client';
import type { Issue, RuntimeLimits, ViewInstance } from '../../model/index.js';
import type { FieldKindRegistry } from '../../filter/index.js';
import type { DatasetDirectoryEntry } from '../../runtime/datasetListing.js';
import {
  DatasetResources,
  type DatasetCatalog,
  type DatasetOverrides,
  type DatasetRefresh,
  type DatasetResource,
  type DatasetWordingStore,
} from '../../runtime/datasetResources.js';
import type { DefineDatasetSpec } from '../../runtime/define/defineDataset.js';
import { callerChangedAbort } from '../../runtime/lifetime.js';
import { onCallerForgotten } from '../../runtime/viewChanges.js';
import type { ViewResource } from '../../runtime/viewEngineOptions.js';
import { ViewEngine, type RuntimeEnvironment } from '../../runtime/index.js';
import type {
  CapabilityAwareViewStore,
  ViewStoreCapabilitiesSnapshot,
} from '../../runtime/viewStoreCapabilities.js';
import type { LocalStorageSnapshotOptions } from '../../store/localStorageSnapshot.js';
import type { ReadOptions } from '../../store/ViewStore.js';
import { appStoreOf, askedOnce } from './viewAppStore.js';
import type { ViewBinding } from './bindings.js';
import type { EntityBinding } from './entityBindings.js';

/** Storage tier resolved for a {@link WowViewApp}. */
export type WowViewStoreTier = 'ephemeral' | 'local' | 'remote';

/** Declarative store configuration accepted by {@link createWowViewApp}. */
export type WowViewAppStoreOption =
  | 'ephemeral'
  | 'local'
  | {
      readonly kind: 'ephemeral';
      readonly seed?: readonly ViewInstance[];
    }
  | {
      readonly kind: 'local';
      readonly namespace?: string;
      readonly seed?: readonly ViewInstance[];
      readonly storage?: LocalStorageSnapshotOptions['storage'];
      readonly events?: LocalStorageSnapshotOptions['events'];
    }
  | {
      readonly kind: 'auto';
      readonly remote: CapabilityAwareViewStore;
      readonly namespace?: string;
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
  /** Shared HTTP fetcher for datasets; a remote `store` is asked through its own. */
  readonly fetcher: NonNullable<WowClientOptions['fetcher']>;
  /** Optional gateway / BFF base path prefix. */
  readonly basePath?: string;
  /** Static code-declared resources (aggregates, boards, etc.). */
  readonly resources?: readonly ViewResource[];
  /** Enable runtime dataset discovery via `GET /wow/dataset`. */
  readonly datasets?: boolean | WowViewAppDatasetsOptions;
  /** View persistence tier or store instance; defaults to `'local'`. */
  readonly store?: WowViewAppStoreOption;
  /** Entity-level bindings (`bindEntity`), for every data workbench of the app. */
  readonly entities?: readonly EntityBinding[];
  /** Per-definition bindings (`bind`) merged alongside dataset auto-bindings. */
  readonly bindings?: readonly ViewBinding[];
  /**
   * Optional caller/tenant suffix isolating the views kept in local storage:
   * of the app's own namespace, and of the one `store` names.
   */
  readonly callerKey?: string;
  readonly environment?: RuntimeEnvironment;
  readonly limits?: Partial<RuntimeLimits>;
  readonly kinds?: FieldKindRegistry;
  text?(key: string): string | undefined;
  onIssue?(issue: Issue): void;
}

/** Result of {@link WowViewApp.ready}: the store in use, and what the first read of the datasets found. */
export interface WowViewAppReady extends DatasetRefresh {
  readonly storeTier: WowViewStoreTier;
  readonly capabilities: ViewStoreCapabilitiesSnapshot | null;
}

/**
 * Assembled L2 view application returned by {@link createWowViewApp}, ready to
 * hand directly to `<ViewHost app={app} />`.
 */
export interface WowViewApp {
  readonly engine: ViewEngine;
  readonly datasetClient: DatasetClient;
  readonly datasets: DatasetResources | null;
  readonly entities: readonly EntityBinding[];
  readonly bindings: readonly ViewBinding[];
  /**
   * Tells `listener` each time `bindings` changes — a refresh of the
   * datasets, by `ready`, `refreshDatasets` or the dataset switcher, derived
   * a route for one — so a host that drew them earlier reads them again
   * (`ViewHost`). Answers the way to stop.
   */
  subscribeBindings?(listener: () => void): () => void;
  /** Probes remote capabilities (when configured) and refreshes discovered datasets. */
  ready(options?: ReadOptions): Promise<WowViewAppReady>;
  /** Refreshes the dataset directory on demand. */
  refreshDatasets(options?: ReadOptions): Promise<DatasetRefresh>;
  /** Disposes the engine and any local storage listeners. */
  dispose(): void;
}

/**
 * One-stop L2 application factory: replaces manual
 * `ViewEngine` + `DatasetClient` + `DatasetResources` + `ViewStore` glue with
 * a single declarative call.
 */
export function createWowViewApp(options: WowViewAppOptions): WowViewApp {
  const clientOptions: WowClientOptions = {
    fetcher: options.fetcher,
    ...(options.basePath === undefined ? {} : { basePath: options.basePath }),
  };
  const datasetClient = new DatasetClient(clientOptions);
  const entities = Object.freeze([...(options.entities ?? [])]);
  const explicitBindings = [...(options.bindings ?? [])];

  const appStore = appStoreOf(options);

  const engine = new ViewEngine({
    resources: options.resources ?? [],
    store: appStore.store,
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
          primaryDatasetCatalog(datasetClient, datasetConfig),
          ...(datasetConfig.extraCatalogs ?? []),
        ],
      })
    : null;

  let dynamicBindings: ViewBinding[] = [...explicitBindings];

  const rebuildBindings = (served: readonly DatasetResource[]) => {
    const route = datasetConfig?.route;
    const derivedById = new Map<string, ViewBinding>();
    if (route)
      for (const resource of served)
        derivedById.set(resource.id, {
          definitionId: resource.id,
          route: id => route(resource, id),
        });
    const mergedIds = new Set<string>();
    const mergedExplicit = explicitBindings.map(explicit => {
      mergedIds.add(explicit.definitionId);
      const auto = derivedById.get(explicit.definitionId);
      return auto && explicit.route === undefined
        ? { ...auto, ...explicit }
        : explicit;
    });
    const derivedOnly = [...derivedById.values()].filter(
      binding => !mergedIds.has(binding.definitionId),
    );
    dynamicBindings = [...derivedOnly, ...mergedExplicit];
    for (const listener of [...bindingListeners]) listener();
  };

  const refreshDatasets = async (
    readOptions: ReadOptions = {},
  ): Promise<DatasetRefresh> => {
    if (!datasets) return { datasets: [], duplicates: [], missing: [] };
    return datasets.refresh(readOptions);
  };

  // One asking for all who call it, left by whoever's signal aborts, and
  // asked again after one that failed (#9946) or once the caller changed: the
  // store in use and the datasets served are what one caller was told, so an
  // asking that outlives theirs is called off rather than answered.
  const ready = askedOnce(async (): Promise<WowViewAppReady> => {
    const { callerEpoch } = engine;
    const requireCalling = () => {
      if (engine.callerEpoch !== callerEpoch) throw callerChangedAbort();
    };
    const { tier, capabilities } = await appStore.decide();
    requireCalling();
    const refreshed = await refreshDatasets();
    requireCalling();
    return { storeTier: tier, capabilities, ...refreshed };
  });
  onCallerForgotten(engine, () => {
    ready.forget();
    datasets?.forgetCaller();
    rebuildBindings([]);
  });

  return {
    engine,
    datasetClient,
    datasets,
    entities,
    get bindings() {
      return dynamicBindings;
    },
    subscribeBindings(listener) {
      bindingListeners.add(listener);
      return () => bindingListeners.delete(listener);
    },
    ready,
    refreshDatasets,
    dispose() {
      engine.dispose();
      appStore.dispose();
    },
  };
}

function primaryDatasetCatalog(
  client: DatasetClient,
  config: WowViewAppDatasetsOptions,
): DatasetCatalog {
  return {
    async list(readOptions) {
      const { datasets, missing } = await client.list({
        ...(config.tag === undefined ? {} : { tag: config.tag }),
        ...(readOptions?.signal === undefined
          ? {}
          : { signal: readOptions.signal }),
      });
      return {
        datasets: datasets.map(entry => ({
          context: entry.context,
          dataset: entry.dataset,
          path: entry.path,
          ...(entry.title ? { title: entry.title } : {}),
          ...(entry.description ? { description: entry.description } : {}),
          ...(entry.tags && entry.tags.length > 0 ? { tags: entry.tags } : {}),
          ...(entry.version ? { version: entry.version } : {}),
        })),
        ...(missing?.length ? { missing } : {}),
      };
    },
    source: ({ context, dataset, path }) =>
      path === undefined
        ? client.dataset(context, dataset)
        : client.fromEntry({ path }),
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
