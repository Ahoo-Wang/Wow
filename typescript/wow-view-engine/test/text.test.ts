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

import { describe, expect, it } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  defineView,
  text,
  textKeyOf,
  withText,
  type Issue,
} from '../src/index.js';
import { say } from '../src/model/text.js';
import { sayDefinition } from '../src/runtime/definitions.js';
import { ordersDefinition, testSource, resourcesOf } from './fixtures.js';
import { describedField, ordersDescriptor } from './fixtures/descriptor.js';

/** host-integration.md 3.1: a definition written in keys, said in words. */
describe('text', () => {
  it('is a string that says which key it stands for', () => {
    const key = text('orders.title');
    expect(typeof key).toBe('string');
    expect(textKeyOf(key)).toBe('orders.title');
    expect(textKeyOf('Orders')).toBeNull();
  });

  it('says every key in a value, and keeps what holds none', () => {
    const plain = { title: 'Orders', fields: [{ label: 'Order' }] };
    expect(withText(plain, () => 'never')).toBe(plain);
    const missing: unknown[] = [];
    const said = withText(
      {
        title: text('title'),
        fields: [{ label: text('order') }, { label: 'Amount' }],
        views: [{ title: text('gone') }],
      },
      key => ({ title: 'Orders', order: 'Order' })[key],
      (key, path) => missing.push([key, path]),
    );
    expect(said).toEqual({
      title: 'Orders',
      fields: [{ label: 'Order' }, { label: 'Amount' }],
      views: [{ title: 'gone' }],
    });
    expect(missing).toEqual([['gone', ['views', 0, 'title']]]);
  });

  it('says a label in a catalogue or a resolver, a key it lacks as the key (`say`, D2)', () => {
    const label = `${text('orders.id')} · ${text('orders.none')}`;
    expect(say(label, { 'orders.id': 'Order' })).toBe('Order · orders.none');
    expect(
      say(label, key => (key === 'orders.id' ? '订单号' : undefined)),
    ).toBe('订单号 · orders.none');
    // A catalogue's inherited members are no words.
    expect(say(text('toString'), {})).toBe('toString');
    const plain = 'Order';
    expect(say(plain, {})).toBe(plain);
  });

  it('says a key where code has put it inside a longer string', () => {
    const words: Record<string, string> = { field: '状态', element: '原因' };
    const joined = `${text('field')} · ${text('element')}`;
    expect(textKeyOf(joined)).toBeNull();
    expect(withText({ label: joined }, key => words[key])).toEqual({
      label: '状态 · 原因',
    });
    const missing: string[] = [];
    expect(
      withText(
        `${text('gone')} is empty`,
        () => undefined,
        key => missing.push(key),
      ),
    ).toBe('gone is empty');
    expect(missing).toEqual(['gone']);
  });

  it('checks the words given at registration, keeping the keys, a key with no words warned of', () => {
    const reported: string[] = [];
    const base = ordersDefinition();
    const engine = new ViewEngine({
      resources: resourcesOf(
        [
          {
            ...base,
            title: text('orders.title'),
            fields: base.fields.map(field =>
              field.name === 'id'
                ? { ...field, label: text('orders.id') }
                : field,
            ),
          },
        ],
        () => testSource(),
      ),
      text: key => (key === 'orders.title' ? '订单' : undefined),
      store: new MemoryViewStore(),
      onIssue: found => reported.push(found.code),
    });
    const definition = engine.definitions.get('orders');
    // Handed out as declared; the words it started with are the screen's
    // to fall back on (`startingWord`, `useSay`).
    expect(definition?.title).toBe(text('orders.title'));
    expect(engine.startingWord('orders.title')).toBe('订单');
    expect(
      definition?.kind === 'data' ? definition.fields[0].label : null,
    ).toBe(text('orders.id'));
    expect(reported).toEqual(['definition.text.unknown']);
    expect(engine.definitionIssues('orders')).toEqual([
      expect.objectContaining({
        code: 'definition.text.unknown',
        params: { key: 'orders.id' },
        path: ['fields', 0, 'label'],
        severity: 'warning',
      }),
    ]);
  });

  describe('built-in Wow system field labels in sayDefinition and ViewEngine (#9196)', () => {
    const systemFields = [
      'aggregateId',
      'tenantId',
      'ownerId',
      'spaceId',
      'version',
      'deleted',
      'firstEventTime',
      'lastEventTime',
      'firstOperator.id',
      'operator.id',
    ] as const;

    const systemDefinition = (
      overrides: {
        title?: string;
        extraFields?: Record<string, string>;
      } = {},
    ) => {
      const base = ordersDescriptor();
      const descriptor = {
        ...base,
        fields: [
          ...base.fields,
          ...systemFields.map(path => describedField(path)),
        ],
      };
      return defineView(descriptor, {
        id: 'orders',
        source: 'orders',
        title: overrides.title ?? 'Orders',
        fields: {
          ...Object.fromEntries(systemFields.map(path => [path, {}])),
          ...overrides.extraFields,
        },
        record: { rowKey: 'aggregateId', paging: 'paged', layouts: ['table'] },
      });
    };

    it('treats built-in label.field.* keys as known in sayDefinition without suppressing unknown keys', () => {
      const definition = systemDefinition();
      expect(sayDefinition(definition).findings).toEqual([]);

      // Host override takes precedence when provided.
      const overridden = sayDefinition(definition, key =>
        key === 'label.field.aggregateId' ? 'Order ID' : undefined,
      );
      expect(overridden.findings).toEqual([]);
      expect(
        overridden.definition.kind === 'data'
          ? overridden.definition.fields[0].label
          : null,
      ).toBe('Order ID');

      // Unknown custom keys, misspelled label.field.* keys, non-built-in
      // UI keys, and embedded unknown keys still emit definition.text.unknown.
      const mixed = systemDefinition({
        title: `${text('label.field.aggregateId')} · ${text('orders.missing')}`,
        extraFields: {
          id: text('label.field.nonexistent'),
          warehouse: text('label.field.search'),
        },
      });
      expect(sayDefinition(mixed).findings).toEqual([
        expect.objectContaining({
          code: 'definition.text.unknown',
          path: ['title'],
          params: { key: 'orders.missing' },
          severity: 'warning',
        }),
        expect.objectContaining({
          code: 'definition.text.unknown',
          params: { key: 'label.field.nonexistent' },
          severity: 'warning',
        }),
        expect.objectContaining({
          code: 'definition.text.unknown',
          params: { key: 'label.field.search' },
          severity: 'warning',
        }),
      ]);
    });

    it('does not warn on built-in label.field.* keys in ViewEngine registration or setText', () => {
      const definition = systemDefinition({ title: text('orders.title') });
      const reported: Issue[] = [];
      const engine = new ViewEngine({
        resources: [{ definition, source: testSource() }],
        text: key => (key === 'orders.title' ? 'Orders' : undefined),
        store: new MemoryViewStore(),
        onIssue: found => reported.push(found),
      });

      expect(reported).toEqual([]);
      expect(engine.definitionIssues('orders')).toEqual([]);

      // A Provider passing only built-in UI chrome (no host keys) does not
      // trigger spurious definition.text.fallback on host keys.
      engine.setText(
        key => (key === 'label.field.aggregateId' ? 'Aggregate ID' : undefined),
        'en',
      );
      expect(reported).toEqual([]);

      // Switching to host-only words without merging UI catalogues does not
      // warn on built-in label.field.* keys.
      engine.setText(
        key => (key === 'orders.title' ? '订单' : undefined),
        'zh-CN',
      );
      expect(reported).toEqual([]);
    });

    it('still warns in ViewEngine when a definition uses a non-built-in label.field.* key', () => {
      const definition = systemDefinition({
        extraFields: { id: text('label.field.nonexistent') },
      });
      const reported: Issue[] = [];
      const engine = new ViewEngine({
        resources: [{ definition, source: testSource() }],
        text: () => undefined,
        store: new MemoryViewStore(),
        onIssue: found => reported.push(found),
      });

      expect(reported).toEqual([
        expect.objectContaining({
          code: 'definition.text.unknown',
          params: { key: 'label.field.nonexistent' },
          severity: 'warning',
        }),
      ]);
      expect(engine.definitionIssues('orders')).toEqual(reported);
    });

    it('checks fallback words for datasets registered after the first setText (#9904)', () => {
      const reported: Issue[] = [];
      const engine = new ViewEngine({
        resources: [{ definition: ordersDefinition(), source: testSource() }],
        text: key =>
          ({
            'sales.title': 'Sales',
            'sales.amount': 'Amount',
          })[key],
        store: new MemoryViewStore(),
        onIssue: found => reported.push(found),
      });

      // First setText runs while no registered definition uses host text keys.
      engine.setText(() => undefined, 'en');
      expect(reported).toEqual([]);

      // Register a dataset later with two text keys present in starting words.
      const base = ordersDefinition({
        id: 'sales',
        source: 'sales',
        title: text('sales.title'),
      });
      engine.register({
        definition: {
          ...base,
          fields: base.fields.map(field =>
            field.name === 'amount'
              ? { ...field, label: text('sales.amount') }
              : field,
          ),
        },
        source: testSource(),
      });

      // A language that translates one of the dataset's keys and misses the
      // other must report `definition.text.fallback` for the missing key.
      engine.setText(
        key => (key === 'sales.title' ? '销售' : undefined),
        'zh-CN',
      );
      expect(reported).toContainEqual(
        expect.objectContaining({
          code: 'definition.text.fallback',
          params: { key: 'sales.amount' },
        }),
      );
    });
  });
});
