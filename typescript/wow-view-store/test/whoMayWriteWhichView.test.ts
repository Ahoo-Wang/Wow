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

/** The service's capabilities map to the view engine's permissions through one mapping, the engine's. */

import { describe, expect, it } from 'vitest';
import { viewPermissionsFromCapabilities } from '@ahoo-wang/wow-view-engine';
import { toViewPermissions } from '../src/index.js';
import type { ViewStoreCapabilities } from '../src/index.js';

describe('#9887 one mapping from capabilities to permissions', () => {
  const capabilities = {
    available: true,
    audiences: {
      personal: { create: true, save: true, rename: true, delete: true },
      shared: { create: false, save: false, rename: false, delete: false },
      system: { edit: false },
    },
    changeAudience: true,
    preferences: { reorder: true, setDefault: true },
    datasetWording: { edit: false },
    limits: { maxPageSize: null, maxViewConfigBytes: 0 },
  } as unknown as ViewStoreCapabilities;
  const scopes = new Map([
    ['p1', 'personal' as const],
    ['s1', 'shared' as const],
  ]);

  it.each([['p1'], ['s1'], ['system:orders:all'], ['unknown']])(
    'answers %s as the engine does',
    id => {
      const resolve = (key: string) => scopes.get(key);
      const ours = toViewPermissions(capabilities, resolve);
      const engine = viewPermissionsFromCapabilities(capabilities, resolve);
      expect(ours.instance(id)).toEqual(engine.instance(id));
      expect({ ...ours, instance: null }).toEqual({
        ...engine,
        instance: null,
      });
    },
  );
});
