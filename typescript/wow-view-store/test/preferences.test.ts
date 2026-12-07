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

/**
 * `WowViewStore.setPreferences` answers what its write did, whatever the
 * read after it does (#7301): the service is the fake, and the read back of
 * the preferences (their snapshot query) is answered 503 once the write has
 * been answered, so the read is refused at the step the store takes it.
 */

import { describe, expect, it, vi } from 'vitest';
import type { WriteOptions } from '@ahoo-wang/wow-view-engine';
import { WowViewStore } from '../src/index.js';
import { problem } from './support/fakeViewStore.js';
import {
  actingAs,
  installFake,
  SHARED_WRITER,
  type Caller,
} from './support.js';

const ALICE: Caller = {
  user: 'alice',
  tenant: 't1',
  roles: [SHARED_WRITER],
  app: 'console',
};

const PREFERENCES_QUERY = '/view-store/view_preferences/snapshot/query';
const SET_PREFERENCES = '/set-view-preferences';

function storeOf(): WowViewStore {
  return new WowViewStore({ fetcher: actingAs(ALICE) });
}

function write(): WriteOptions {
  return { requestId: `r-${crypto.randomUUID()}` };
}

/**
 * The fake service, with the preferences' read refused (503) from the first
 * write of them on, and that write's result rewritten by `answer` when
 * given. Answers the paths the store asked for, in order.
 */
function readBackRefused(
  answer?: (response: Response) => Response | Promise<Response>,
) {
  const fake = installFake();
  const real = fake.fetch;
  const paths: string[] = [];
  let written = false;
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const path = new URL(String(input)).pathname;
      paths.push(path);
      if (written && path === PREFERENCES_QUERY)
        return problem(503, undefined, 'The snapshots cannot be read now.');
      const response = await real(input, init);
      if (!path.endsWith(SET_PREFERENCES)) return response;
      written = true;
      return answer ? answer(response) : response;
    }),
  );
  return { paths };
}

describe('WowViewStore.setPreferences, when the read after its write fails', () => {
  it('answers a conflict as CONFLICT, without the preferences it could not read', async () => {
    const { paths } = readBackRefused();
    // Answered with its version, so nothing is read back: they are at 1.
    await storeOf().setPreferences(
      'orders',
      { order: ['a'], defaultInstanceId: null, revision: '0' },
      write(),
    );

    const failure = await storeOf()
      .setPreferences(
        'orders',
        { order: ['b'], defaultInstanceId: null, revision: '0' },
        write(),
      )
      .catch((error: unknown) => error);

    expect(failure).toMatchObject({ code: 'CONFLICT', preferences: undefined });
    // The read was tried, and refused: the engine reads them itself.
    expect(paths[paths.length - 1]).toBe(PREFERENCES_QUERY);
  });

  it('answers a write that landed without its version at the version it expected moved on', async () => {
    const { paths } = readBackRefused(async response => {
      const body = (await response.json()) as Record<string, unknown>;
      return new Response(JSON.stringify({ ...body, version: null }), {
        headers: { 'Content-Type': 'application/json' },
      });
    });

    const answered = await storeOf().setPreferences(
      'orders',
      { order: ['a'], defaultInstanceId: null, revision: '0' },
      write(),
    );

    expect(answered).toMatchObject({ order: ['a'], revision: '1' });
    expect(paths[paths.length - 1]).toBe(PREFERENCES_QUERY);
  });
});
