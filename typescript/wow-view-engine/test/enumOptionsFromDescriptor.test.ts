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

import type {
  FieldDescriptor,
  QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import { enumOptionsFromDescriptor } from '../src/index.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

function makeDescriptor(fields: FieldDescriptor[]): QueryModelDescriptor {
  return {
    ...ordersDescriptor(),
    fields,
  };
}

describe('enumOptionsFromDescriptor', () => {
  it('returns empty list for nullish, unknown, or non-enum fields', () => {
    const descriptor = makeDescriptor([
      describedField('state.name'),
      describedField('state.empty', { enum: [] }),
    ]);

    expect(enumOptionsFromDescriptor(null, 'state.status')).toEqual([]);
    expect(enumOptionsFromDescriptor(undefined, 'state.status')).toEqual([]);
    expect(enumOptionsFromDescriptor(descriptor, 'state.missing')).toEqual([]);
    expect(enumOptionsFromDescriptor(descriptor, 'state.name')).toEqual([]);
    expect(enumOptionsFromDescriptor(descriptor, 'state.empty')).toEqual([]);
  });

  it('derives labels from trimmed descriptions with fallback to stringified values and tone overlays', () => {
    const descriptor = makeDescriptor([
      describedField('state.status', {
        aliases: ['status'],
        enum: [
          { value: 'ACTIVE', description: '  Active  ' },
          { value: 'PAUSED', description: '   ' },
          { value: 'CLOSED' },
          { value: 0, description: 'Zero' },
          { value: true, description: 'Ignored boolean' },
        ],
      }),
    ]);

    expect(
      enumOptionsFromDescriptor(descriptor, 'state.status', {
        ACTIVE: 'success',
        CLOSED: 'danger',
      }),
    ).toEqual([
      { value: 'ACTIVE', label: 'Active', tone: 'success' },
      { value: 'PAUSED', label: 'PAUSED' },
      { value: 'CLOSED', label: 'CLOSED', tone: 'danger' },
      { value: 0, label: 'Zero' },
    ]);

    // Resolves via descriptor alias too.
    expect(enumOptionsFromDescriptor(descriptor, 'status')).toHaveLength(4);
  });

  it('supports custom labelExtractor with entry and field description, prototype-safe tone lookup, and element scopes', () => {
    const descriptor = makeDescriptor([
      describedField('state.stage', {
        description: 'Workflow stage lifecycle',
        enum: [
          { value: 'DRAFT', description: 'Draft: editable before publish' },
          {
            value: 'PUBLISHED',
            description: 'Published：visible to downstream consumers',
          },
          { value: 'toString', description: '' },
        ],
      }),
      describedField('state.items.kind', {
        scope: 'state.items',
        enum: [{ value: 'STANDARD', description: 'Standard item' }],
      }),
    ]);

    const seenFieldDescriptions: (string | undefined)[] = [];
    const options = enumOptionsFromDescriptor(
      descriptor,
      'state.stage',
      { DRAFT: 'warning', PUBLISHED: 'info' },
      {
        labelExtractor: (entry, fieldDescription) => {
          seenFieldDescriptions.push(fieldDescription);
          const text = entry.description ?? '';
          return text.split(/[:：]/)[0] ?? '';
        },
      },
    );

    expect(seenFieldDescriptions).toEqual([
      'Workflow stage lifecycle',
      'Workflow stage lifecycle',
      'Workflow stage lifecycle',
    ]);
    expect(options).toEqual([
      { value: 'DRAFT', label: 'Draft', tone: 'warning' },
      { value: 'PUBLISHED', label: 'Published', tone: 'info' },
      { value: 'toString', label: 'toString' },
    ]);

    expect(
      enumOptionsFromDescriptor(descriptor, 'state.items.kind', undefined, {
        scope: 'state.items',
      }),
    ).toEqual([{ value: 'STANDARD', label: 'Standard item' }]);
  });
});
