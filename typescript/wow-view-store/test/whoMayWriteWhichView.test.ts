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

/** Role and capability permissions offer a view's writes by its audience. */

import { describe, expect, it } from 'vitest';
import {
  createRoleViewPermissions,
  toViewPermissions,
  VIEW_STORE_ROLES,
} from '../src/index.js';
import type { ViewStoreCapabilities } from '../src/index.js';

const SCOPES = new Map([
  ['p1', 'personal'],
  ['s1', 'shared'],
  ['sys1', 'system'],
] as const);
const scopeOf = (id: string) => SCOPES.get(id as 'p1');

const NONE = {
  save: false,
  rename: false,
  delete: false,
  changeAudience: false,
};

describe('#9887 role permissions offer a view’s writes by its audience', () => {
  it.each([
    [
      [],
      'p1',
      { save: true, rename: true, delete: true, changeAudience: false },
    ],
    [[], 's1', NONE],
    [[], 'sys1', NONE],
    [[], 'evicted', NONE],
    [
      [VIEW_STORE_ROLES.SHARED_WRITER],
      's1',
      { save: true, rename: true, delete: true, changeAudience: true },
    ],
    [[VIEW_STORE_ROLES.SHARED_WRITER], 'sys1', NONE],
    [
      [VIEW_STORE_ROLES.SYSTEM_WRITER],
      'sys1',
      { save: true, rename: true, delete: true, changeAudience: false },
    ],
  ])('roles %j, view %s', (roles, id, expected) => {
    const permissions = createRoleViewPermissions(
      () => roles,
      scopeOf,
    )('orders');
    expect(permissions.instance(id)).toEqual(expected);
  });

  it('offers nothing for a view whose audience the store does not know', () => {
    const open = { create: true, save: true, rename: true, delete: true };
    const capabilities = {
      available: true,
      audiences: { personal: open, shared: open, system: { edit: true } },
      changeAudience: true,
      preferences: { reorder: true, setDefault: true },
      datasetWording: { edit: true },
      limits: { maxPageSize: null, maxViewConfigBytes: 0 },
    } as unknown as ViewStoreCapabilities;
    expect(
      toViewPermissions(capabilities, scopeOf).instance('evicted'),
    ).toEqual(NONE);
  });
});
