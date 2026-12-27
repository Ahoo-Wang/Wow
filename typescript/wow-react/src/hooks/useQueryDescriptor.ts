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
  Problem,
  QueryModelClient,
  RequestOptions,
} from '@ahoo-wang/wow-client';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { useTaggedResource } from '../internal/useTaggedResource.js';

/**
 * Options for {@link useQueryDescriptor}.
 * @experimental
 */
export interface UseQueryDescriptorOptions {
  /** Whether to fetch on mount and when `client` changes; `true` by default. */
  readonly enabled?: boolean;
  /**
   * What the descriptor depends on beside the client and the options, such as
   * the caller in force: a change of it drops what was read and reads again.
   */
  readonly key?: string;
  /** Additional request options forwarded to `client.describe(...)`. */
  readonly requestOptions?: Omit<RequestOptions, 'signal'>;
}

/**
 * Return value of {@link useQueryDescriptor}.
 *
 * @typeParam R - The query model's record type.
 * @typeParam FIELDS - The query model's field paths.
 * @experimental
 */
export interface UseQueryDescriptorReturn<
  R = Record<string, unknown>,
  FIELDS extends string = string,
> {
  /** The loaded capability descriptor, or `undefined` until loaded. */
  readonly descriptor: QueryModelDescriptor | undefined;
  /** Current `ETag` version of the descriptor, when reported. */
  readonly version: string | undefined;
  /**
   * A query client bound to the same route with `client.withDescriptor(descriptor)`
   * auto-applied once `descriptor` has loaded; `undefined` until then.
   */
  readonly readyClient: QueryModelClient<R, FIELDS> | undefined;
  /** Whether a descriptor fetch is currently in flight. */
  readonly loading: boolean;
  /** Why the latest fetch failed, or `undefined`. */
  readonly error: Error | undefined;
  /** The RFC 9457 problem when `error` is a `WowProblemError`, else `undefined`. */
  readonly problem: Problem | undefined;
  /** Reloads the descriptor conditionally via `If-None-Match`. */
  readonly reload: () => Promise<void>;
}

/**
 * Headless hook that loads a query model's capability descriptor (`GET …/query`)
 * and exposes `readyClient` with {@link QueryModelClient.withDescriptor}
 * auto-applied so subsequent queries need no extra `describe()` round-trip.
 *
 * What was read is dropped in the render that changes `client`, `key` or
 * `requestOptions`, or turns `enabled` off: another caller may query other fields.
 *
 * @param client - The {@link QueryModelClient} to describe, or `null`/`undefined` to stay idle
 * @param options - Optional enable flag, caller key, and request options
 * @experimental
 */
export function useQueryDescriptor<
  R = Record<string, unknown>,
  FIELDS extends string = string,
>(
  client: QueryModelClient<R, FIELDS> | null | undefined,
  options?: UseQueryDescriptorOptions,
): UseQueryDescriptorReturn<R, FIELDS> {
  const enabled = options?.enabled ?? true;
  const active = client != null && enabled;
  const resource = useTaggedResource<QueryModelDescriptor>({
    active,
    owner: client,
    subKey: client?.path,
    key: options?.key,
    requestOptions: options?.requestOptions,
    fetch: async (version, requestOptions) => {
      const result = await client!.describe(version, requestOptions);
      return result.notModified
        ? result
        : {
            notModified: false,
            version: result.version ?? result.descriptor.version,
            data: result.descriptor,
          };
    },
  });

  const descriptor = resource.data;
  const readyClient =
    client != null && descriptor !== undefined
      ? client.withDescriptor(descriptor)
      : undefined;

  return {
    descriptor,
    version: resource.version,
    readyClient,
    loading: resource.loading,
    error: resource.error,
    problem: resource.problem,
    reload: resource.reload,
  };
}
