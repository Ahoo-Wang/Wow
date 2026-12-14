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

import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import { afterEach, describe, expect, it } from 'vitest';
import { installFetchFixture, USERS_ROUTE } from './http.js';
import { fixtureUsers } from './users.js';

const HOST = 'https://api.example.test';
const activeFilter = { op: FilterOperator.EQ, field: 'active', value: true };
const inactiveFilter = { op: FilterOperator.EQ, field: 'active', value: false };

describe('installFetchFixture (#9115)', () => {
  let uninstall: (() => void) | undefined;

  afterEach(() => {
    uninstall?.();
    uninstall = undefined;
  });

  it('honours filters for single, list, stream, paged and count queries', async () => {
    uninstall = installFetchFixture();

    const single = await fetch(`${HOST}${USERS_ROUTE}`, {
      method: 'POST',
      body: JSON.stringify({ kind: 'single', filter: inactiveFilter }),
    });
    expect(single.status).toBe(200);
    expect(await single.json()).toEqual(fixtureUsers[1]);

    const list = await fetch(`${HOST}${USERS_ROUTE}`, {
      method: 'POST',
      body: JSON.stringify({ kind: 'list', filter: activeFilter, limit: 20 }),
    });
    expect(list.status).toBe(200);
    expect(await list.json()).toEqual({
      list: [fixtureUsers[0]],
      limited: false,
    });

    const stream = await fetch(`${HOST}${USERS_ROUTE}`, {
      method: 'POST',
      headers: { Accept: 'text/event-stream' },
      body: JSON.stringify({ kind: 'list', filter: activeFilter, limit: 20 }),
    });
    expect(stream.status).toBe(200);
    const streamText = await stream.text();
    expect(streamText).toContain('"name":"Ada"');
    expect(streamText).not.toContain('"name":"Lin"');

    const paged = await fetch(`${HOST}${USERS_ROUTE}`, {
      method: 'POST',
      body: JSON.stringify({
        kind: 'paged',
        filter: activeFilter,
        pagination: { index: 1, size: 10 },
      }),
    });
    expect(paged.status).toBe(200);
    expect(await paged.json()).toEqual({
      list: [fixtureUsers[0]],
      total: 1,
      exact: true,
    });

    const count = await fetch(`${HOST}${USERS_ROUTE}`, {
      method: 'POST',
      body: JSON.stringify({ kind: 'count', filter: activeFilter }),
    });
    expect(count.status).toBe(200);
    expect(await count.json()).toEqual({ count: 1, exact: true });
  });

  it('returns all users when no filter is given', async () => {
    uninstall = installFetchFixture();
    const answer = await fetch(`${HOST}${USERS_ROUTE}`, {
      method: 'POST',
      body: JSON.stringify({ kind: 'count' }),
    });
    expect(await answer.json()).toEqual({ count: 2, exact: true });
  });
});
