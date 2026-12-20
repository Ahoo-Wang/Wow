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

/** A view's writes are offered by its audience: who may write that audience. */

import { describe, expect, it } from 'vitest';
import { instanceAbilities } from '../src/runtime/permissions.js';
import type { ViewPermissions } from '../src/index.js';

const ALL = { save: true, rename: true, delete: true, changeAudience: true };

const permissions = (createShared: boolean): ViewPermissions => ({
  createPersonal: true,
  createShared,
  reorder: true,
  setDefault: true,
  editSystem: false,
  editDatasetWording: false,
  // A store answering by id, which does not know the id's audience.
  instance: () => ALL,
});

describe('#9887 a shared view is written by who may write shared views', () => {
  it.each([
    ['shared', false, false],
    ['shared', true, true],
    ['personal', false, true],
  ] as const)(
    'a %s view, createShared %s: save, rename and delete %s',
    (scope, createShared, may) => {
      const found = instanceAbilities(
        { id: 'v-1', scope },
        permissions(createShared),
      );
      expect(found).toMatchObject({ save: may, rename: may, delete: may });
      if (scope === 'shared') expect(found.changeAudience).toBe(may);
    },
  );

  it('leaves a store kept in this browser alone: it has no shared writer to ask', () => {
    const found = instanceAbilities(
      { id: 'v-1', scope: 'shared' },
      { ...permissions(false), local: true },
    );
    expect(found).toMatchObject({ save: true, rename: true, delete: true });
  });
});
