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

/*
 * A kanban move's `{value}` is the lane it goes to, as the board names it
 * (#10148): the moved field's option, else the move's form's, with or
 * without a form — the word the assistant's question says too.
 */

import { describe, expect, it } from 'vitest';
import type { FieldDefinition } from '../src/index.js';
import { actionValueOf } from '../src/react/actionValue.js';
import type { RecordAction } from '../src/runtime/actions.js';

const fields: FieldDefinition[] = [
  {
    name: 'status',
    label: 'Status',
    kind: 'string',
    options: [
      { value: 'NEW', label: 'New' },
      { value: 'SHIPPED', label: 'Shipped' },
    ],
  },
];

const bare = {
  id: 'move',
  label: 'Move',
  moves: 'status',
  confirm: { title: 'Move {record} to {value}?' },
} as unknown as RecordAction;

describe('the lane a kanban move names (#10148)', () => {
  it('is the moved field’s option, with no form', () => {
    expect(actionValueOf(bare, { status: 'SHIPPED' }, undefined, fields)).toBe(
      'Shipped',
    );
  });

  it('is the field’s option over the form’s, as the board draws the lanes', () => {
    const formed = {
      ...bare,
      form: {
        status: {
          label: 'Status',
          options: [{ value: 'SHIPPED', label: 'Sent' }],
        },
      },
    } as unknown as RecordAction;
    expect(
      actionValueOf(formed, { status: 'SHIPPED' }, undefined, fields),
    ).toBe('Shipped');
    // With no field options to read, the form's.
    expect(actionValueOf(formed, { status: 'SHIPPED' })).toBe('Sent');
  });

  it('is the value as it is, where no option names it', () => {
    expect(actionValueOf(bare, { status: 'LOST' }, undefined, fields)).toBe(
      'LOST',
    );
  });

  it('is a number no option names as it is, and nothing for a value that says no lane', () => {
    expect(actionValueOf(bare, { status: 7 }, undefined, fields)).toBe('7');
    expect(actionValueOf(bare, { status: true }, undefined, fields)).toBeNull();
    expect(actionValueOf(bare, {}, undefined, fields)).toBeNull();
  });

  it('is the form’s option where the moved field declares none', () => {
    const formed = {
      ...bare,
      form: {
        status: {
          label: 'Status',
          options: [{ value: 'SHIPPED', label: 'Sent' }],
        },
      },
    } as unknown as RecordAction;
    const plain: FieldDefinition[] = [
      { name: 'status', label: 'Status', kind: 'string' },
    ];
    expect(actionValueOf(formed, { status: 'SHIPPED' }, undefined, plain)).toBe(
      'Sent',
    );
  });
});
