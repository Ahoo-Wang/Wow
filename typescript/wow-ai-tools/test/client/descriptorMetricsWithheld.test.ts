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
 * A descriptor's declared metrics reach the assistant with the value of each
 * condition on a field the descriptor withholds masked.
 */

import { describe, expect, it } from 'vitest';
import type { QueryModelDescriptor } from '@ahoo-wang/wow-client/dsl';
import { summarizeDescriptor } from '../../src/client/registryPolicies.js';
import { TEST_DESCRIPTOR } from './fixtures.js';

const metric = (field: string, value: unknown) => ({
  name: `by-${field}`,
  metric: {
    type: 'count',
    alias: `by-${field}`,
    filter: {
      op: 'and',
      operands: [
        { op: 'eq', field, value },
        { op: 'in', field: 'state.status', values: ['PAID'] },
      ],
    },
  },
});

function summarized(
  overrides: Partial<QueryModelDescriptor>,
): readonly Record<string, unknown>[] {
  return summarizeDescriptor({
    ...TEST_DESCRIPTOR,
    ...overrides,
  } as QueryModelDescriptor).metrics as unknown as Record<string, unknown>[];
}

describe("a descriptor's declared metrics", () => {
  it('mask the value of a condition on a sensitive field, at either level', () => {
    const metrics = summarized({
      metrics: [
        metric('state.ssn', '123-45-6789'),
        metric('state.phone', '+1 555 0100'),
      ],
    } as Partial<QueryModelDescriptor>);
    const text = JSON.stringify(metrics);
    expect(text).not.toContain('123-45-6789');
    expect(text).not.toContain('+1 555 0100');
    expect(text).toContain('state.ssn');
    expect(text).toContain('PAID');
  });

  it('mask the value of a condition on a column the access masks, a joined one included', () => {
    const metrics = summarized({
      metrics: [metric('state.region', 'North'), metric('crm.tier', 'gold')],
      access: {
        scoped: true,
        maskedColumns: ['state.region'],
        joinMasks: [{ source: 'crm', columns: ['crm.tier'] }],
      },
    } as Partial<QueryModelDescriptor>);
    const text = JSON.stringify(metrics);
    expect(text).not.toContain('North');
    expect(text).not.toContain('gold');
  });

  it('keep a condition on a plain field as declared', () => {
    const [only] = summarized({
      metrics: [metric('state.name', 'Ada')],
    } as Partial<QueryModelDescriptor>);
    expect(JSON.stringify(only)).toContain('Ada');
  });
});
