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
 * The first save of a view named by a group offers the view's subject as
 * its name where the group is on a field the definition withholds, and the
 * view's own name otherwise.
 */

import { renderHook } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import type { DataViewDefinition } from '../src/index.js';
import type { SaveCommands } from '../src/react/useSaveCommands.js';
import {
  useFirstSaveNamed,
  type HeldView,
} from '../src/react/workbench/heldView.js';
import { ordersDefinition } from './fixtures.js';

const definition = (sensitivity?: object): DataViewDefinition => {
  const base = ordersDefinition();
  return {
    ...base,
    fields: [
      ...base.fields,
      {
        name: 'contact',
        label: 'Contact',
        kind: 'string',
        ...(sensitivity ? { sensitivity } : {}),
      },
    ],
  } as DataViewDefinition;
};

const held = {
  named: {
    subject: 'Orders',
    conditions: [{ field: 'contact', operator: 'eq', value: '13800001111' }],
  },
} as unknown as HeldView;

const commands = {} as SaveCommands;

describe('the name a first save offers', () => {
  it('is the subject where the group is on a withheld field', () => {
    const { result } = renderHook(() =>
      useFirstSaveNamed(
        commands,
        held,
        definition({ level: 'pii', comparable: true }),
      ),
    );
    expect(result.current.firstSaveTitle).toBe('Orders');
  });

  it('is the view’s own where the field is not withheld, or no group names it', () => {
    const shown = renderHook(() =>
      useFirstSaveNamed(commands, held, definition()),
    );
    expect(shown.result.current).toBe(commands);
    const unnamed = renderHook(() =>
      useFirstSaveNamed(
        commands,
        null,
        definition({ level: 'pii', comparable: true }),
      ),
    );
    expect(unnamed.result.current).toBe(commands);
  });
});
