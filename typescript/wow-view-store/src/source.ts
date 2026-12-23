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

import type { DatasetClient } from '@ahoo-wang/wow-client';
import {
  snapshotSource,
  type DatasetCatalog,
  type SnapshotSourceOptions,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';

/**
 * What a `DatasetCatalog` reads of a Wow **V10** service's datasets: the
 * directory (`GET /wow/dataset`) and each dataset's query client, which is a
 * `ViewSource` as it is. A host spreads it into the catalog it hands
 * `DatasetResources`, beside its own `overrides` and `wordings`:
 *
 * ```ts
 * const datasets = new DatasetClient({ fetcher });
 * new DatasetResources(engine, {
 *   catalogs: {
 *     ...datasetCatalogOf(datasets),
 *     wordings: new WowDatasetWordings({ fetcher }),
 *   },
 * });
 * ```
 *
 * Each dataset is queried on the path the directory lists, and the services a
 * dataset BFF could not list are named (`DatasetDirectoryList.missing`). A
 * V10 directory lists only the datasets it serves; no version of theirs is
 * handed on, so a changed dataset is told by its descriptor's version, which
 * the engine checks on its own schedule.
 */
export function datasetCatalogOf(
  client: DatasetClient,
): Pick<DatasetCatalog, 'list' | 'source'> {
  return {
    async list(options) {
      const { datasets, missing } = await client.list(options);
      return {
        datasets: datasets.map(entry => ({
          context: entry.context,
          dataset: entry.dataset,
          path: entry.path,
          ...(entry.title ? { title: entry.title } : {}),
        })),
        ...(missing?.length ? { missing } : {}),
      };
    },
    source: ({ context, dataset, path }) =>
      path === undefined
        ? client.dataset(context, dataset)
        : client.fromEntry({ path }),
  };
}

/**
 * Options for {@link snapshotViewSource}.
 *
 * @typeParam T - The snapshot record type passed to `normalizeRecord`.
 */
export type SnapshotViewSourceOptions<T extends object = object> =
  SnapshotSourceOptions<T>;

/**
 * Adapts a snapshot `QueryModelClient` (or any {@link ViewSource}) for the view
 * engine beside {@link datasetCatalogOf}, with optional `fullRecords`
 * projection removal, `extraFields`, and per-record normalization while
 * preserving `describe` and `readsNumberExactly`.
 *
 * @param client - A snapshot query client or compatible `ViewSource`
 * @param options - Projection and record-normalization options
 */
export function snapshotViewSource<T extends object = object>(
  client: ViewSource,
  options: SnapshotViewSourceOptions<T> = {},
): ViewSource {
  return snapshotSource<T>(client, options);
}
