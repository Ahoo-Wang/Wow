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

import { afterEach, describe, expect, it, vi } from 'vitest';
import { FilterOperator, SensitivityLevel } from '@ahoo-wang/wow-client/dsl';
import { fieldLookupOf } from '@ahoo-wang/wow-client/spi';
import {
  createWowCatalogProvider,
  createWowClientTools,
} from '../../src/client.js';
import {
  collectExpressionFields,
  validateFilterExpression,
} from '../../src/client/descriptorValidation.js';
import { resolveManifestSchema } from '../../src/client/manifestSchema.js';
import { stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

describe('wow-client tools edge behavioral coverage', () => {
  it('returns aborted error from describeCommand when AbortSignal aborts during manifest fetch', async () => {
    const controller = new AbortController();
    stubFetch(() => {
      controller.abort();
      return Promise.reject(new DOMException('Aborted', 'AbortError'));
    });

    const provider = createWowCatalogProvider({
      services: { crm: { fetcher: testFetcher() } },
      defaultService: 'crm',
    });

    const result = await provider.describeCommand({
      service: 'crm',
      command: 'crm.customer.CreateCustomer',
      signal: controller.signal,
    });
    expect(result.ok).toBe(false);
    expect(result.code).toBe('aborted');
  });

  it('tolerates non-string schema.required entries and unrecognized JSON Schema types during command body validation', async () => {
    const customManifest = structuredClone(TEST_MANIFEST) as unknown as {
      $defs: Record<string, Record<string, unknown>>;
    };
    customManifest.$defs.CreateCustomer = {
      type: 'object',
      required: ['name', 123],
      properties: {
        name: { type: 'string' },
        customPayload: { type: 'custom-extension-type' },
      },
    };

    const tools = createWowClientTools({
      services: {
        crm: {
          fetcher: testFetcher(),
          manifest: customManifest as unknown as typeof TEST_MANIFEST,
        },
      },
      defaultService: 'crm',
      profile: 'full',
      commandPolicy: {
        enabled: true,
        allowedCommands: ['crm.customer.CreateCustomer'],
      },
    });

    const cmdTool = tools.find(t => t.name === 'wow_command_execute')!;
    const checked = await cmdTool.precheck?.({
      service: 'crm',
      command: 'crm.customer.CreateCustomer',
      body: { name: 'Acme', customPayload: { anything: true } },
    });
    expect(checked).toEqual(expect.objectContaining({ allowed: true }));
  });

  it('handles non-object expression nodes and rejects non-comparable non-confidential fields in expression filters', () => {
    const fields: string[] = [];
    collectExpressionFields(null, fields);
    collectExpressionFields('literal', fields);
    collectExpressionFields(
      {
        type: 'binary',
        left: { type: 'field', field: 'amount' },
        right: null,
      },
      fields,
    );
    expect(fields).toEqual(['amount']);

    const baseField = structuredClone(TEST_DESCRIPTOR.fields[0]);
    const descriptor = {
      ...structuredClone(TEST_DESCRIPTOR),
      fields: [
        ...structuredClone(TEST_DESCRIPTOR.fields),
        {
          ...baseField,
          path: 'hashedEmail',
          aliases: [],
          sensitivity: {
            level: SensitivityLevel.DISPLAY,
            comparable: false,
            selectable: true,
            groupable: false,
          },
        },
      ],
    };
    const lookup = fieldLookupOf(descriptor);
    const issues = validateFilterExpression(
      {
        op: FilterOperator.EXPRESSION,
        expression: {
          type: 'binary',
          operator: 'eq',
          left: { type: 'field', field: 'hashedEmail' },
          right: { type: 'literal', value: 'abc' },
        },
      },
      descriptor,
      lookup,
    );
    expect(issues.some(msg => msg.includes('hashedEmail'))).toBe(true);
  });

  it('skips undefined property values when resolving manifest schemas', () => {
    const resolved = resolveManifestSchema(
      {
        type: 'object',
        description: undefined,
        properties: {
          id: { type: 'string' },
        },
      },
      {},
      'input',
    );
    expect(resolved).toEqual({
      type: 'object',
      properties: {
        id: { type: 'string' },
      },
    });
  });
});
