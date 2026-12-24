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

import { DatasetClient, type RequestOptions } from '@ahoo-wang/wow-client';
import { sharedRead, type SharedRead } from './sharedRead.js';
import type { HttpFetcherLike } from './viewStoreCapabilities.js';

/** Dataset directory entry returned by `GET /wow/dataset` (structurally identical to `DatasetEntry`). */
export interface CachedDatasetEntry {
  readonly name: string;
  readonly context: string;
  readonly dataset: string;
  readonly title?: string | null;
  readonly description?: string | null;
  readonly version?: string | null;
  readonly tags?: readonly string[];
  readonly path: string;
  /**
   * The upstreams of a dataset BFF that gave no listing when this entry was
   * resolved by name: one of them may serve a dataset of the same name (#10822).
   * Omitted when the listing was whole or when the caller passed an explicit path.
   */
  readonly missing?: readonly string[];
}

/**
 * The dataset directory as the widgets of a page share it (`listDatasetsCached`).
 * @experimental
 */
export interface CachedDatasetList {
  readonly datasets: readonly CachedDatasetEntry[];
  /**
   * The upstreams of a dataset BFF that gave it no listing: their datasets may
   * exist, and are not in `datasets`. Empty when the listing is whole.
   */
  readonly missing: readonly string[];
}

/**
 * A dataset the directory does not list while it misses the upstreams
 * `missing`: it may be one of theirs, so it is not told of as not found.
 */
export class DatasetUnlistedError extends Error {
  constructor(
    readonly dataset: string,
    readonly missing: readonly string[],
  ) {
    super(
      `Dataset [${dataset}] is not listed, but ${missing.join(', ')} gave no listing: it may be one of theirs.`,
    );
  }
}

/**
 * Fetcher-scoped directory cache (`GET /wow/dataset`): multiple embedded
 * widgets on one page sharing a `Fetcher` resolve authoritative `DatasetEntry`
 * routes (including federated BFF prefixes) with a single directory request.
 */
const DIRECTORY_CACHE = new WeakMap<
  object,
  Map<string, SharedRead<CachedDatasetList>>
>();

function cacheKey(
  basePath: string | undefined,
  tag: string | undefined,
): string {
  return `${basePath ?? ''}\u0000${tag ?? ''}`;
}

/**
 * Lists dataset directory entries through a fetcher-scoped cache so sibling
 * `<QuickAnalysis />` / `<QuickTable />` instances share one `/wow/dataset`
 * lookup. A lookup that failed, that misses an upstream, or that every caller
 * gave up is let go so the next one asks again; one caller's `signal` ends its
 * own wait alone.
 * @experimental
 */
export function listDatasetsCached(
  fetcher: HttpFetcherLike,
  options: {
    basePath?: string;
    tag?: string;
    signal?: AbortSignal;
    force?: boolean;
  } = {},
): Promise<CachedDatasetList> {
  const key = cacheKey(options.basePath, options.tag);
  let bucket = DIRECTORY_CACHE.get(fetcher);
  if (!bucket) {
    bucket = new Map();
    DIRECTORY_CACHE.set(fetcher, bucket);
  }
  if (!options.force) {
    const held = bucket.get(key);
    if (held) return held.join(options.signal);
  }
  const client = new DatasetClient({
    fetcher: fetcher as never,
    ...(options.basePath === undefined ? {} : { basePath: options.basePath }),
  });
  const requestOptions: RequestOptions & { tag?: string } = {
    ...(options.tag === undefined ? {} : { tag: options.tag }),
  };
  const letGo = () => {
    if (bucket.get(key) === pending) bucket.delete(key);
  };
  const pending: SharedRead<CachedDatasetList> = sharedRead(async signal => {
    try {
      const { datasets, missing = [] } = await client.list({
        ...requestOptions,
        signal,
      });
      if (missing.length > 0) letGo();
      return { datasets, missing };
    } catch (error) {
      letGo();
      throw error;
    }
  }, letGo);
  bucket.set(key, pending);
  return pending.join(options.signal);
}

/**
 * Resolves a dataset identifier (`'context.dataset'` or `{ context, dataset }`
 * or an explicit `DatasetEntry`) through the fetcher-scoped directory cache,
 * returning the authoritative `DatasetEntry` (preserving a federated BFF's
 * `path`) or `null` when absent from the directory. One absent from a
 * directory that misses an upstream may be there: that rejects, naming the
 * upstreams.
 * @experimental
 */
export async function resolveDatasetEntry(
  fetcher: HttpFetcherLike,
  dataset:
    | string
    | Pick<
        CachedDatasetEntry,
        'context' | 'dataset' | 'path' | 'title' | 'version'
      >,
  options: { basePath?: string; signal?: AbortSignal; force?: boolean } = {},
): Promise<CachedDatasetEntry | null> {
  if (
    typeof dataset !== 'string' &&
    typeof dataset.path === 'string' &&
    dataset.path.trim() !== ''
  ) {
    return {
      name: `${dataset.context}.${dataset.dataset}`,
      context: dataset.context,
      dataset: dataset.dataset,
      path: dataset.path,
      ...(dataset.title === undefined ? {} : { title: dataset.title }),
      ...(dataset.version === undefined ? {} : { version: dataset.version }),
    };
  }
  const targetName =
    typeof dataset === 'string'
      ? dataset.trim()
      : `${dataset.context}.${dataset.dataset}`;
  const { datasets, missing } = await listDatasetsCached(fetcher, options);
  const found = datasets.find(
    entry =>
      entry.name === targetName ||
      `${entry.context}.${entry.dataset}` === targetName,
  );
  if (!found && missing.length > 0)
    throw new DatasetUnlistedError(targetName, missing);
  if (!found) return null;
  return missing.length > 0 ? { ...found, missing } : found;
}

/**
 * Evicts cached `/wow/dataset` entries for `fetcher` (all or one `basePath`/`tag`).
 * @experimental
 */
export function invalidateDatasetDirectoryCache(
  fetcher: HttpFetcherLike,
  options?: { basePath?: string; tag?: string },
): void {
  const bucket = DIRECTORY_CACHE.get(fetcher);
  if (!bucket) return;
  if (!options) {
    bucket.clear();
    return;
  }
  bucket.delete(cacheKey(options.basePath, options.tag));
}
