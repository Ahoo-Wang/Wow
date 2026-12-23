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

import { vi } from 'vitest';
import { Fetcher } from '@ahoo-wang/fetcher';
import { CommandResultStatus, type Stage } from '@ahoo-wang/wow-client';
import {
  commandResultOf,
  developmentCaller,
} from '@ahoo-wang/wow-client/testing';
import {
  fakeViewStore,
  type FakeViewStore,
  type FakeViewStoreOptions,
} from './support/fakeViewStore.js';

export const BASE_URL = 'http://view-store.test/';

/** Who asks: the headers the service's caller resolver reads. */
export interface Caller {
  user?: string;
  /** The owner of its scope: the user when left out; none when null. */
  owner?: string | null;
  tenant?: string;
  roles?: readonly string[];
  app?: string;
}

/** The role that writes the owner `(shared)`: a tenant's own. */
export const SHARED_WRITER = 'view-store.shared-writer';

/**
 * The role that writes the stored system views: a platform role, which
 * counts only for a caller of `(platform)`; held elsewhere, every request is
 * refused.
 */
export const SYSTEM_WRITER = 'view-store.system-writer';

/** Both writer roles of the service as shipped, held together in `(platform)`. */
export const WRITER_ROLES = [SHARED_WRITER, SYSTEM_WRITER] as const;

/**
 * A Fetcher on {@link BASE_URL} that asks as `caller`, by default the owner
 * of its personal views; the anonymous caller without a user.
 */
export function actingAs({ user, owner = user, ...caller }: Caller): Fetcher {
  const fetcher = new Fetcher({ baseURL: BASE_URL });
  if (user !== undefined)
    fetcher.interceptors.request.use(
      developmentCaller({
        user,
        ...(owner === null || owner === undefined ? {} : { owner }),
        ...caller,
      }),
    );
  return fetcher;
}

/** Installs the fake service as the global `fetch`, for this test. */
export function installFake(options?: FakeViewStoreOptions): FakeViewStore {
  const fake = fakeViewStore(options);
  vi.stubGlobal('fetch', vi.fn(fake.fetch));
  return fake;
}

/**
 * Installs the fake service behind a gateway that serves it under `prefix`
 * only, for this test: a request under the prefix reaches the fake without
 * it, any other is a route the gateway does not serve (404, no code).
 * `paths` holds every path the gateway was asked for, in order.
 */
export function installGateway(
  prefix: string,
  options?: FakeViewStoreOptions,
): FakeViewStore & { paths: string[] } {
  const fake = fakeViewStore(options);
  const paths: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(input instanceof Request ? input.url : String(input));
      paths.push(url.pathname);
      if (!url.pathname.startsWith(`${prefix}/`))
        return new Response(null, { status: 404 });
      url.pathname = url.pathname.slice(prefix.length);
      return fake.fetch(url, init);
    }),
  );
  return { ...fake, paths };
}

/** The members of the service's own refusal of a command with `code`, given at `stage`. */
export function refusedAt(stage: Stage, code: string) {
  const result = commandResultOf(
    {
      type: { context: 'view-store', name: 'view' },
      tenantId: 't1',
      id: 'v1',
    },
    {
      status: CommandResultStatus.REJECTED,
      hop: { stage, context: 'view-store' },
      error: { code, message: 'No' },
    },
  );
  return { code, retry: 'none', result };
}
