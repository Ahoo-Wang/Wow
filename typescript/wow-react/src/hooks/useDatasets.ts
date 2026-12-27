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
  DatasetClient,
  DatasetEntry,
  DatasetList,
  Problem,
  RequestOptions,
} from '@ahoo-wang/wow-client';
import { useTaggedResource } from '../internal/useTaggedResource.js';

const EMPTY_DATASETS: readonly DatasetEntry[] = [];
const NONE_MISSING: readonly string[] = [];

/**
 * Options for {@link useDatasets}.
 * @experimental
 */
export interface UseDatasetsOptions {
  /** Optional discovery tag filter (`GET /wow/dataset?tag=<tag>`). */
  readonly tag?: string;
  /** Whether to fetch on mount and when inputs change; `true` by default. */
  readonly enabled?: boolean;
  /**
   * What the datasets served depend on beside the client and the options, such
   * as the caller in force: a change of it drops what was read and reads again.
   */
  readonly key?: string;
  /** Additional request options forwarded to `client.listTagged(...)`. */
  readonly requestOptions?: Omit<RequestOptions, 'signal'>;
}

/**
 * Return value of {@link useDatasets}.
 * @experimental
 */
export interface UseDatasetsReturn {
  /** The datasets visible to the caller; empty until loaded. */
  readonly datasets: readonly DatasetEntry[];
  /**
   * The upstreams of a federated dataset BFF that gave it no listing
   * (`DatasetList.missing`): their datasets may exist, so say that they are
   * missing. Empty when `datasets` is the whole listing, and until loaded.
   */
  readonly missing: readonly string[];
  /** Current `ETag` version of the dataset list, when the server reports one: a listing with something `missing` has none. */
  readonly version: string | undefined;
  /** Whether a directory fetch is currently in flight. */
  readonly loading: boolean;
  /** Why the latest fetch failed, or `undefined`. */
  readonly error: Error | undefined;
  /** The RFC 9457 problem when `error` is a `WowProblemError`, else `undefined`. */
  readonly problem: Problem | undefined;
  /** Reloads the dataset directory conditionally via `If-None-Match`. */
  readonly reload: () => Promise<void>;
}

/**
 * Headless hook that discovers datasets from `GET /wow/dataset` via a
 * {@link DatasetClient}, supporting optional `tag` filtering and `ETag`/304
 * reloads.
 *
 * What was read is dropped in the render that changes `client`, `tag`, `key` or
 * `requestOptions`, or turns `enabled` off: another caller sees other datasets.
 *
 * @param client - The {@link DatasetClient} to fetch through, or `null`/`undefined` to stay idle
 * @param options - Optional tag filter, enable flag, caller key, and request options
 * @experimental
 */
export function useDatasets(
  client: DatasetClient | null | undefined,
  options?: UseDatasetsOptions,
): UseDatasetsReturn {
  const tag = options?.tag;
  const enabled = options?.enabled ?? true;
  const active = client != null && enabled;
  const resource = useTaggedResource<DatasetList>({
    active,
    owner: client,
    subKey: tag,
    key: options?.key,
    requestOptions: options?.requestOptions,
    fetch: async (version, requestOptions) => {
      const result = await client!.listTagged(version, {
        ...requestOptions,
        ...(tag ? { tag } : {}),
      });
      return result.notModified
        ? result
        : {
            notModified: false,
            version: result.version,
            data: result.list,
          };
    },
  });

  return {
    datasets: resource.data?.datasets ?? EMPTY_DATASETS,
    missing: resource.data?.missing ?? NONE_MISSING,
    version: resource.version,
    loading: resource.loading,
    error: resource.error,
    problem: resource.problem,
    reload: resource.reload,
  };
}
