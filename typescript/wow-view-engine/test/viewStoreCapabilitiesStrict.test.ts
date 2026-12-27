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

import { describe, expect, it, vi } from 'vitest';
import {
  probeRemoteViewStoreCapabilities,
  ViewStoreError,
  type ViewStoreCapabilitiesSnapshot,
} from '../src/index.js';

const VALID_CAPABILITIES: ViewStoreCapabilitiesSnapshot = {
  available: true,
  audiences: {
    personal: { create: true, save: true, rename: true, delete: false },
    shared: { create: false, save: false, rename: false, delete: false },
    system: { edit: true },
  },
  changeAudience: true,
  preferences: { reorder: true, setDefault: false },
  datasetWording: { edit: true },
  limits: { maxPageSize: 100, maxViewConfigBytes: 65536 },
};

describe('probeRemoteViewStoreCapabilities strict validation', () => {
  it.each([
    [
      'missing nested audience/preferences/limits objects',
      { available: true, audiences: {} },
    ],
    [
      'non-boolean personal.create',
      {
        ...VALID_CAPABILITIES,
        audiences: {
          ...VALID_CAPABILITIES.audiences,
          personal: {
            ...VALID_CAPABILITIES.audiences.personal,
            create: 'yes',
          },
        },
      },
    ],
    [
      'non-boolean changeAudience',
      { ...VALID_CAPABILITIES, changeAudience: 1 },
    ],
    ['missing preferences', { ...VALID_CAPABILITIES, preferences: undefined }],
    ['missing datasetWording', { ...VALID_CAPABILITIES, datasetWording: null }],
    [
      'negative maxPageSize',
      {
        ...VALID_CAPABILITIES,
        limits: { maxPageSize: -1, maxViewConfigBytes: 1024 },
      },
    ],
    [
      'non-integer maxPageSize',
      {
        ...VALID_CAPABILITIES,
        limits: { maxPageSize: 12.5, maxViewConfigBytes: 1024 },
      },
    ],
    [
      'negative maxViewConfigBytes',
      {
        ...VALID_CAPABILITIES,
        limits: { maxPageSize: 100, maxViewConfigBytes: -1 },
      },
    ],
    [
      'corrupt payload with available: false',
      { available: false, audiences: 'corrupt' },
    ],
  ])('rejects invalid capabilities payload: %s', async (_label, payload) => {
    const fetcher = {
      fetch: vi.fn(async () => ({
        ok: true,
        status: 200,
        json: async () => payload,
      })),
    };
    const caught = await probeRemoteViewStoreCapabilities(
      fetcher,
      '/api',
    ).catch((error: unknown) => error);
    expect(caught).toBeInstanceOf(ViewStoreError);
    expect(caught).toMatchObject({
      name: 'ViewStoreError',
      code: 'UNAVAILABLE',
    });
  });
});
