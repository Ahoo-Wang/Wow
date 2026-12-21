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

import type { Fetcher, FetchRequestInit } from '@ahoo-wang/fetcher';
import {
  getWowClientOptions,
  type WowClientOptions,
} from '@ahoo-wang/wow-client';

/**
 * The options of the generated clients a store builds: the host's fetcher
 * (wrapped with a default `timeout` when configured), base path, default wait
 * and space header, and none of the store's own options.
 */
export function clientOptions(
  options: WowClientOptions & { readonly timeout?: number },
): WowClientOptions {
  const { fetcher, basePath, defaultWaitMs, spaceHeader, timeout } = options;
  if (timeout !== undefined) {
    if (
      typeof timeout !== 'number' ||
      !Number.isFinite(timeout) ||
      timeout <= 0
    )
      throw new RangeError(
        `A view store's timeout is a positive finite number of milliseconds: ${timeout}.`,
      );
  }
  const defaults = fetcher ? getWowClientOptions(fetcher) : undefined;
  const resolvedBasePath = basePath ?? defaults?.basePath;
  const resolvedDefaultWaitMs = defaultWaitMs ?? defaults?.defaultWaitMs;
  const resolvedSpaceHeader = spaceHeader ?? defaults?.spaceHeader;
  const resolvedFetcher =
    fetcher && timeout !== undefined
      ? withDefaultTimeout(fetcher, timeout)
      : fetcher;
  return {
    ...(resolvedFetcher === undefined ? {} : { fetcher: resolvedFetcher }),
    ...(resolvedBasePath === undefined ? {} : { basePath: resolvedBasePath }),
    ...(resolvedDefaultWaitMs === undefined
      ? {}
      : { defaultWaitMs: resolvedDefaultWaitMs }),
    ...(resolvedSpaceHeader === undefined
      ? {}
      : { spaceHeader: resolvedSpaceHeader }),
  };
}

function withDefaultTimeout(fetcher: Fetcher, timeout: number): Fetcher {
  const wrapped = Object.create(fetcher) as Fetcher;
  wrapped.fetch = (
    url: string,
    request?: FetchRequestInit,
    options?: Parameters<Fetcher['fetch']>[2],
  ) =>
    fetcher.fetch(
      url,
      request?.timeout === undefined ? { ...request, timeout } : request,
      options,
    );
  return wrapped;
}
