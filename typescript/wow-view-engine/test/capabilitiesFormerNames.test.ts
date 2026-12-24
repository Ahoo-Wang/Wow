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
 * A source may describe itself anew while a view of it is open, and give a
 * field another name, or take back the one it gave. The names it gave before
 * are read as the ones it gives now.
 */

import {
  FilterOperator,
  type FieldDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { describe, expect, it } from 'vitest';
import {
  builtinFieldKindRegistry,
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type FieldDefinition,
  type RecordViewConfig,
} from '../src/index.js';
import {
  narrowDefinition,
  withFormerNames,
} from '../src/capabilities/index.js';
import { canonicalFieldPath } from '../src/model/index.js';
import { definitionInForce } from '../src/runtime/definitionInForce.js';
import {
  ordersDefinition,
  recordConfig,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';
import {
  describedField,
  ordersDescriptor,
  read,
} from './fixtures/descriptor.js';

const declaring = (...fields: FieldDefinition[]): DataViewDefinition =>
  ordersDefinition({ fields: [...ordersDefinition().fields, ...fields] });
const text = (name: string): FieldDefinition => ({
  name,
  label: name,
  kind: 'string',
});
const described = (version: string, ...fields: FieldDescriptor[]) => {
  const base = ordersDescriptor({ version });
  return { ...base, fields: [...base.fields, ...fields] };
};
const named = (path: string, ...aliases: string[]) =>
  describedField(path, { aliases });

/** What each of `names` is read as once the source has described itself so, in turn. */
function readAs(
  declared: DataViewDefinition,
  names: readonly string[],
  ...sources: readonly FieldDescriptor[][]
) {
  const former = new Map<string, string>();
  return sources.map((fields, at) => {
    const { definition } = narrowDefinition(
      declared,
      described(String(at), ...fields),
      builtinFieldKindRegistry,
    );
    const { narrowing } = withFormerNames(declared, definition, former);
    return names.map(name =>
      canonicalFieldPath(name, narrowing?.renamed ?? {}),
    );
  });
}

describe('a name its source gave a field before', () => {
  it('is read as the one it has now, whatever the source still lists', () => {
    expect(
      readAs(
        declaring(text('buyer')),
        ['buyer', 'customer', 'client'],
        [named('customer', 'buyer')],
        [named('client', 'buyer', 'customer')],
        [named('buyer')],
        [named('customer', 'buyer')],
        // The definition's name is no name of the source's any longer.
        [named('payer')],
      ),
    ).toEqual([
      ['customer', 'customer', 'client'],
      ['client', 'client', 'client'],
      ['buyer', 'buyer', 'buyer'],
      ['customer', 'customer', 'customer'],
      ['buyer', 'buyer', 'buyer'],
    ]);
  });

  it('is read so inside a list, and where the list is renamed', () => {
    const lines: FieldDefinition = {
      ...text('lines'),
      kind: 'array',
      elements: [text('code'), text('unit')],
    };
    const inside = (scope: string, code: FieldDescriptor) => [
      { ...code, scope },
      describedField(`${scope}.unit`, { scope }),
    ];
    expect(
      readAs(
        declaring(lines),
        ['items', 'items.code', 'items.sku', 'items.unit', 'items.note'],
        [
          named('items', 'lines'),
          ...inside('items', named('items.sku', 'items.code')),
        ],
        [named('lines'), ...inside('lines', named('lines.sku', 'lines.code'))],
        [
          named('rows', 'lines'),
          ...inside('rows', named('rows.key', 'rows.code')),
        ],
      ),
    ).toEqual([
      ['items', 'items.sku', 'items.sku', 'items.unit', 'items.note'],
      ['lines', 'lines.sku', 'lines.sku', 'lines.unit', 'lines.note'],
      ['rows', 'rows.key', 'rows.key', 'rows.unit', 'rows.note'],
    ]);
  });

  const PII = { sensitivity: { level: 'pii', comparable: true } } as const;
  it.each<[string, FieldDefinition[], FieldDescriptor[], string[]]>([
    [
      'another field has it now',
      [text('buyer'), text('payer')],
      [named('buyer'), named('customer', 'payer')],
      ['payer', 'payer.mail'],
    ],
    [
      'another field lies in it now',
      [text('buyer'), text('mail')],
      [named('buyer'), named('customer.mail', 'mail')],
      ['client', 'mail'],
    ],
    [
      'the source withholds it now',
      [text('buyer')],
      [describedField('customer', PII)],
      ['client', 'client.mail'],
    ],
    [
      'the source withholds a part of it now',
      [text('buyer')],
      [describedField('customer.mail', PII)],
      ['client', 'client.mail'],
    ],
  ])('is read as it is where %s', (_where, fields, now, then) => {
    const names = ['customer', 'customer.mail'];
    expect(
      readAs(
        declaring(...fields),
        names,
        [named('customer', 'buyer'), named('payer'), named('mail')],
        now,
        [named('client', 'buyer'), named('payer'), named('mail')],
      ),
      // Once that is over, as the name of the field that had it last.
    ).toEqual([names, names, then]);
  });

  it('is read as it is where the source withholds what it lies in', () => {
    expect(
      readAs(
        declaring(text('buyer')),
        ['place.buyer'],
        [named('place.buyer', 'buyer')],
        [named('buyer'), describedField('place', PII)],
        [named('buyer'), named('place')],
      ),
    ).toEqual([['place.buyer'], ['place.buyer'], ['buyer']]);
  });

  it('is read as the field the definition declares by it', () => {
    expect(
      readAs(
        declaring(text('buyer'), text('customer')),
        ['customer'],
        [named('customer', 'buyer')],
        [named('buyer'), named('client', 'customer')],
      ),
    ).toEqual([['customer'], ['client']]);
  });
});

describe('a view open while its source describes itself anew', () => {
  async function opened() {
    const { environment, advance } = testEnvironment();
    let now = described('1', named('customer', 'buyer'));
    const definition = declaring(text('buyer'));
    const sourceOf = () =>
      testSource({ describe: () => Promise.resolve(read(now)) });
    const engine = new ViewEngine({
      environment,
      resources: resourcesOf([definition], sourceOf),
      store: new MemoryViewStore({
        instances: [
          {
            id: 'theirs',
            definitionId: 'orders',
            title: 'Theirs',
            scope: 'personal',
            revision: '1',
            config: recordConfig({
              filter: {
                op: 'and',
                children: [
                  { field: 'buyer', operator: FilterOperator.EQ, value: 'Ada' },
                ],
              },
            }),
          },
        ],
      }),
    });
    const runtime = await engine.open('theirs');
    return {
      engine,
      runtime,
      sourceOf,
      definition,
      asked: () =>
        (runtime.getSnapshot().draft as RecordViewConfig).filter.children,
      describeAs: (version: string, field: FieldDescriptor) => {
        now = described(version, field);
        advance(5 * 60 * 1000);
        runtime.refresh();
        return expect
          .poll(() => definitionInForce(engine, 'orders'))
          .toMatchObject({ narrowing: { version } });
      },
    };
  }

  it('asks by the name its field has now, and stays unchanged', async () => {
    const { asked, describeAs, runtime } = await opened();
    expect(asked()).toMatchObject([{ field: 'customer' }]);
    for (const [version, field] of [
      ['2', named('client', 'buyer')],
      ['3', named('buyer')],
    ] as const) {
      await describeAs(version, field);
      expect(asked()).toMatchObject([{ field: field.path }]);
      expect(runtime.getSnapshot()).toMatchObject({ issues: [], dirty: false });
    }
  });

  it('is named so still once its data is registered again', async () => {
    const { definition, engine, sourceOf, describeAs } = await opened();
    engine.register({ definition, source: sourceOf() });
    expect(definitionInForce(engine, 'orders')).toBe(definition);
    void engine.open('system:orders:all');
    await describeAs('2', named('client', 'buyer'));
    expect(definitionInForce(engine, 'orders')).toMatchObject({
      narrowing: { renamed: { buyer: 'client', customer: 'client' } },
    });
  });
});
