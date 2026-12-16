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

import { useCallback } from 'react';
import type {
  AccessValues,
  CommandResult,
  DatasetActionRequest,
  DatasetActionSendOptions,
  DatasetActionsClient,
  DatasetActionTarget,
  DatasetEntry,
  Problem,
  ReferenceActions,
  RequestOptions,
  Snapshot,
} from '@ahoo-wang/wow-client';
import { useTaggedResource } from '../internal/useTaggedResource.js';

/**
 * Options for {@link useDatasetActions}.
 *
 * @experimental
 */
export interface UseDatasetActionsOptions {
  /** Whether to fetch on mount and when inputs change; `true` by default. */
  readonly enabled?: boolean;
  /** Additional request options forwarded to `client.list(...)`. */
  readonly requestOptions?: Omit<RequestOptions, 'signal'>;
}

/**
 * Return value of {@link useDatasetActions}.
 *
 * @experimental
 */
export interface UseDatasetActionsReturn {
  /** Discovered reference actions, or `undefined` when absent or not yet loaded. */
  readonly actions: ReferenceActions | undefined;
  /** Current `ETag` version of the reference actions, when reported. */
  readonly version: string | undefined;
  /** Whether an actions discovery fetch is currently in flight. */
  readonly loading: boolean;
  /** Why the latest discovery fetch failed, or `undefined`. */
  readonly error: Error | undefined;
  /** The RFC 9457 problem when `error` is a `WowProblemError`, else `undefined`. */
  readonly problem: Problem | undefined;
  /** Reloads the reference actions (no-op when `entry?.actionsPath` is absent). */
  readonly reload: () => Promise<void>;
  /**
   * Sends a row command (`POST {actionsPath}/{field}/{command}`). Rejects with
   * a `TypeError` when `client` or `entry?.actionsPath` is absent.
   */
  readonly send: <R = Record<string, unknown>>(
    field: string,
    command: string,
    request: DatasetActionRequest,
    options?: DatasetActionSendOptions,
  ) => Promise<CommandResult<R>>;
  /**
   * Reads live aggregate state preview via the relative subpath
   * `GET {actionsPath}/{field}/state?id={id}&tenantId={tenantId?}`. Rejects
   * with a `TypeError` when `client` or `entry?.actionsPath` is absent.
   */
  readonly readState: <S = unknown, A = AccessValues>(
    field: string,
    target: DatasetActionTarget,
    options?: RequestOptions,
  ) => Promise<Snapshot<S, A>>;
}

function actionsPathOf(
  entry: Pick<DatasetEntry, 'actionsPath'> | string | null | undefined,
): string | undefined {
  const raw = typeof entry === 'string' ? entry : entry?.actionsPath;
  return typeof raw === 'string' && raw.trim() !== '' ? raw : undefined;
}

/**
 * Headless hook for dataset reference row actions and live state preview.
 *
 * When `entry?.actionsPath` is absent or blank, the hook skips fetching
 * completely (zero 404 probing) and leaves `actions` `undefined`.
 *
 * @param client - The {@link DatasetActionsClient} to call through
 * @param entry - A {@link DatasetEntry} (or `actionsPath` string), or `null`/`undefined`
 * @param options - Optional enable flag and request options
 * @experimental
 */
export function useDatasetActions(
  client: DatasetActionsClient | null | undefined,
  entry: Pick<DatasetEntry, 'actionsPath'> | string | null | undefined,
  options?: UseDatasetActionsOptions,
): UseDatasetActionsReturn {
  const actionsPath = actionsPathOf(entry);
  const enabled = options?.enabled ?? true;
  const active = client != null && actionsPath !== undefined && enabled;

  const resource = useTaggedResource<ReferenceActions>({
    active,
    owner: client,
    subKey: actionsPath,
    clearWhenInactive: client == null || actionsPath === undefined,
    requestOptions: options?.requestOptions,
    fetch: async (version, requestOptions) => {
      const result = await client!.list(actionsPath!, version, requestOptions);
      return result.notModified
        ? result
        : {
            notModified: false,
            version: result.version,
            data: result.actions,
          };
    },
  });

  const send = useCallback(
    <R = Record<string, unknown>>(
      field: string,
      command: string,
      request: DatasetActionRequest,
      sendOptions?: DatasetActionSendOptions,
    ): Promise<CommandResult<R>> => {
      if (client == null || actionsPath === undefined) {
        return Promise.reject(
          new TypeError(
            'Dataset actionsPath is required to send a dataset row action.',
          ),
        );
      }
      return client.send<R>(actionsPath, field, command, request, sendOptions);
    },
    [client, actionsPath],
  );

  const readState = useCallback(
    <S = unknown, A = AccessValues>(
      field: string,
      target: DatasetActionTarget,
      readOptions?: RequestOptions,
    ): Promise<Snapshot<S, A>> => {
      if (client == null || actionsPath === undefined) {
        return Promise.reject(
          new TypeError(
            'Dataset actionsPath is required to read dataset reference state.',
          ),
        );
      }
      return client.readState<S, A>(actionsPath, field, target, readOptions);
    },
    [client, actionsPath],
  );

  return {
    actions: resource.data,
    version: resource.version,
    loading: resource.loading,
    error: resource.error,
    problem: resource.problem,
    reload: resource.reload,
    send,
    readState,
  };
}
