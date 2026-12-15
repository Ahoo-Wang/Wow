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

import { readFileSync } from 'node:fs';
import ts from 'typescript';
import { describe, expect, expectTypeOf, it } from 'vitest';
import {
  QueryConstraintTypes,
  QueryFieldRoles,
  TimeUnit,
  type DynamicFieldDescriptor,
  type FieldDescriptor,
  type QueryModelDescriptor,
  type QuerySemanticType,
  type RecordDescriptor,
  type StreamDescriptor,
} from '../../src/dsl.js';

/**
 * A source file of the Kotlin query model, by its path under
 * `query/query/src/main/kotlin/me/ahoo/wow/query/`.
 */
function kotlinSource(path: string): string {
  return readFileSync(
    new URL(
      `../../../../query/query/src/main/kotlin/me/ahoo/wow/query/${path}`,
      import.meta.url,
    ),
    'utf8',
  );
}

/**
 * The constraint types the Kotlin query model names, in source order: the
 * ConstraintDescriptor's, then the events models' (`UnpinnedEvents`).
 */
function kotlinConstraintTypes(): Record<string, string> {
  const source = kotlinSource('descriptor/QueryModelDescriptor.kt');
  const companion = source.slice(
    source.indexOf('data class ConstraintDescriptor'),
  );
  // The events models' constraint is declared beside the policy that lists it.
  const events = kotlinSource('events/UnpinnedEvents.kt');
  const eventsCompanion = events.slice(events.indexOf('companion object'));
  return Object.fromEntries(
    [
      ...companion.matchAll(/const val (\w+) = "([^"]*)"/g),
      ...eventsCompanion.matchAll(/const val (\w+): String = "([^"]*)"/g),
    ].map(([, name, value]) => [name, value]),
  );
}

describe('QueryConstraintTypes', () => {
  it('knows every constraint type the Kotlin query model names', () => {
    expect(Object.entries(QueryConstraintTypes)).toEqual(
      Object.entries(kotlinConstraintTypes()),
    );
  });
});

/**
 * The roles Kotlin names in a field's `role`: every `SystemField`, the
 * system fields a root operator targets, then the model's times the
 * FieldDescriptor companion names, in source order.
 */
function kotlinFieldRoles(): Record<string, string> {
  const spec = kotlinSource('spec/FilterOperatorSpec.kt');
  const start = spec.indexOf('{', spec.indexOf('enum class SystemField'));
  const systemFields = spec
    .slice(start + 1, spec.indexOf('}', start))
    .match(/[A-Z][A-Z_]*/g)!;
  const descriptor = kotlinSource('descriptor/QueryModelDescriptor.kt');
  const field = descriptor.slice(
    descriptor.indexOf('data class FieldDescriptor'),
    descriptor.indexOf('data class EnumValueDescriptor'),
  );
  return Object.fromEntries([
    // A system field's role is its wire name: TENANT_ID is tenant-id.
    ...systemFields.map(name => [name, name.toLowerCase().replace(/_/g, '-')]),
    ...[...field.matchAll(/const val (\w+) = "([^"]*)"/g)].map(
      ([, name, value]) => [name, value],
    ),
  ]);
}

describe('QueryFieldRoles', () => {
  it('knows every role the Kotlin model names', () => {
    expect(Object.entries(QueryFieldRoles)).toEqual(
      Object.entries(kotlinFieldRoles()),
    );
  });
});

/**
 * Every `data class` in `QueryModelDescriptor.kt` mapped to its primary
 * constructor properties in source order.
 */
function kotlinDescriptors(): Record<string, string[]> {
  const source = kotlinSource('descriptor/QueryModelDescriptor.kt');
  const descriptors: Record<string, string[]> = {};
  for (const match of source.matchAll(/data class (\w+)\(/g)) {
    const name = match[1]!;
    const open = match.index! + match[0].length - 1;
    let depth = 0;
    let close = open;
    for (let i = open; i < source.length; i += 1) {
      if (source[i] === '(') depth += 1;
      else if (source[i] === ')') {
        depth -= 1;
        if (depth === 0) {
          close = i;
          break;
        }
      }
    }
    const header = source.slice(open + 1, close);
    descriptors[name] = [...header.matchAll(/\bval (\w+):/g)].map(
      ([, prop]) => prop!,
    );
  }
  return descriptors;
}

/**
 * Every exported `*Descriptor` interface in `src/dsl/descriptor.ts` and
 * `src/dsl/fieldDescriptor.ts`, mapped to its property names in source order.
 */
function typescriptDescriptors(): Record<string, string[]> {
  const descriptors: Record<string, string[]> = {};
  for (const file of ['descriptor.ts', 'fieldDescriptor.ts']) {
    const text = readFileSync(
      new URL(`../../src/dsl/${file}`, import.meta.url),
      'utf8',
    );
    const source = ts.createSourceFile(file, text, ts.ScriptTarget.Latest);
    for (const statement of source.statements) {
      if (
        !ts.isInterfaceDeclaration(statement) ||
        !statement.modifiers?.some(
          modifier => modifier.kind === ts.SyntaxKind.ExportKeyword,
        ) ||
        !statement.name.text.endsWith('Descriptor')
      ) {
        continue;
      }
      descriptors[statement.name.text] = statement.members.flatMap(member =>
        ts.isPropertySignature(member) && ts.isIdentifier(member.name)
          ? [member.name.text]
          : [],
      );
    }
  }
  return descriptors;
}

const KOTLIN_DESCRIPTORS = kotlinDescriptors();
const TYPESCRIPT_DESCRIPTORS = typescriptDescriptors();

/**
 * Cross-layer wire descriptors introduced ahead of JVM emission by D623/D624
 * §6.2 (`SemanticMetricDescriptor`, `DatasetAccessDescriptor`,
 * `DatasetJoinMaskDescriptor`). Every other `*Descriptor` interface must match
 * `QueryModelDescriptor.kt` 1:1.
 */
const FORWARD_WIRE_DESCRIPTORS = new Set([
  'SemanticMetricDescriptor',
  'DatasetAccessDescriptor',
  'DatasetJoinMaskDescriptor',
]);

/**
 * Optional forward wire members introduced by D623/D624 §6.2 on existing
 * descriptor interfaces before the JVM descriptor PR adds them. Every
 * Kotlin-declared member must still appear first in exact Kotlin source order.
 */
const FORWARD_WIRE_MEMBERS: Record<string, readonly string[]> = {
  QueryModelDescriptor: ['metrics', 'access'],
  FieldDescriptor: ['exactNumber', 'group'],
  SensitivityDescriptor: ['aggregatable', 'mask'],
};

const QUERY_MODEL_MEMBERS = [
  'model',
  'version',
  'timeZone',
  'record',
  'limits',
  'analysis',
  'fields',
  'elements',
  'dynamic',
  'constraints',
  'metrics',
  'access',
] as const;

const RECORD_MEMBERS = [
  'identity',
  'paging',
  'defaultScope',
  'rootOperators',
  'search',
  'stream',
] as const;

const FIELD_MEMBERS = [
  'path',
  'role',
  'types',
  'kind',
  'nullable',
  'semantic',
  'enum',
  'title',
  'description',
  'sensitivity',
  'project',
  'filter',
  'sort',
  'aggregate',
  'scope',
  'deprecated',
  'aliases',
  'exactNumber',
  'group',
] as const;

const DYNAMIC_FIELD_MEMBERS = [
  'pattern',
  'types',
  'kind',
  'nullable',
  'semantic',
  'filter',
  'sort',
  'aggregate',
  'excludedKeys',
] as const;

describe('QueryModelDescriptor parity with Kotlin', () => {
  it('declares the exact set of descriptor interfaces Kotlin declares plus explicit D623/D624 wire additions', () => {
    const kotlinNames = Object.keys(KOTLIN_DESCRIPTORS);
    const tsNames = Object.keys(TYPESCRIPT_DESCRIPTORS).filter(
      name => !FORWARD_WIRE_DESCRIPTORS.has(name),
    );
    expect(tsNames.sort()).toEqual(kotlinNames.sort());
    for (const name of FORWARD_WIRE_DESCRIPTORS) {
      expect(TYPESCRIPT_DESCRIPTORS[name]).toBeDefined();
    }
  });

  it.each(Object.keys(KOTLIN_DESCRIPTORS))(
    '%s has the exact members Kotlin declares (with only explicit D623/D624 optional additions)',
    name => {
      const forward = FORWARD_WIRE_MEMBERS[name] ?? [];
      const expected = [
        ...KOTLIN_DESCRIPTORS[name]!,
        ...forward.filter(m => !KOTLIN_DESCRIPTORS[name]!.includes(m)),
      ];
      expect(TYPESCRIPT_DESCRIPTORS[name]).toEqual(expected);
    },
  );

  it('holds the compiled TypeScript interfaces to the Kotlin members', () => {
    expectTypeOf<(typeof QUERY_MODEL_MEMBERS)[number]>().toEqualTypeOf<
      keyof QueryModelDescriptor
    >();
    expectTypeOf<(typeof RECORD_MEMBERS)[number]>().toEqualTypeOf<
      keyof RecordDescriptor
    >();
    expectTypeOf<RecordDescriptor['stream']>().toEqualTypeOf<
      StreamDescriptor | undefined
    >();
    expectTypeOf<StreamDescriptor>().toEqualTypeOf<{ resumable: boolean }>();
    expectTypeOf<(typeof FIELD_MEMBERS)[number]>().toEqualTypeOf<
      keyof FieldDescriptor
    >();
    expectTypeOf<(typeof DYNAMIC_FIELD_MEMBERS)[number]>().toEqualTypeOf<
      keyof DynamicFieldDescriptor
    >();
    expect([...QUERY_MODEL_MEMBERS]).toEqual([
      ...KOTLIN_DESCRIPTORS['QueryModelDescriptor']!,
      ...FORWARD_WIRE_MEMBERS['QueryModelDescriptor']!.filter(
        m => !KOTLIN_DESCRIPTORS['QueryModelDescriptor']!.includes(m),
      ),
    ]);
    expect([...RECORD_MEMBERS]).toEqual(KOTLIN_DESCRIPTORS['RecordDescriptor']);
    expect([...FIELD_MEMBERS]).toEqual([
      ...KOTLIN_DESCRIPTORS['FieldDescriptor']!,
      ...FORWARD_WIRE_MEMBERS['FieldDescriptor']!.filter(
        m => !KOTLIN_DESCRIPTORS['FieldDescriptor']!.includes(m),
      ),
    ]);
    expect([...DYNAMIC_FIELD_MEMBERS]).toEqual(
      KOTLIN_DESCRIPTORS['DynamicFieldDescriptor'],
    );
  });

  it('say whether a value may be null and what it means alike', () => {
    expectTypeOf<DynamicFieldDescriptor['nullable']>().toEqualTypeOf<
      FieldDescriptor['nullable']
    >();
    expectTypeOf<DynamicFieldDescriptor['semantic']>().toEqualTypeOf<
      FieldDescriptor['semantic']
    >();
    expectTypeOf<DynamicFieldDescriptor['excludedKeys']>().toEqualTypeOf<
      string[][] | undefined
    >();
  });
});

describe('QuerySemanticType', () => {
  it('holds a money field to exactly one of currency and currencyField', () => {
    expectTypeOf({
      type: 'money',
      currency: 'CNY',
      scale: 2,
    } as const).toMatchTypeOf<QuerySemanticType>();
    expectTypeOf({
      type: 'money',
      currencyField: 'currency',
      scale: 2,
    } as const).toMatchTypeOf<QuerySemanticType>();
    expectTypeOf({
      type: 'decimal',
      scale: 4,
    } as const).toMatchTypeOf<QuerySemanticType>();
    const invalid = () => {
      const both: QuerySemanticType = {
        type: 'money',
        currency: 'CNY',
        // @ts-expect-error A money field names one currency source, not both.
        currencyField: 'currency',
        scale: 2,
      };
      // @ts-expect-error A money field names a currency source.
      const neither: QuerySemanticType = { type: 'money', scale: 2 };
      // @ts-expect-error scale is always sent.
      const unscaled: QuerySemanticType = { type: 'decimal' };
      return [both, neither, unscaled];
    };
    expect(typeof invalid).toBe('function');
  });

  it('holds a duration to its unit and a reference to one way of naming its aggregate', () => {
    expectTypeOf({
      type: 'duration',
      timeUnit: TimeUnit.SECONDS,
    } as const).toMatchTypeOf<QuerySemanticType>();
    expectTypeOf({
      type: 'reference',
      contextName: 'example-service',
      aggregateName: 'product',
    } as const).toMatchTypeOf<QuerySemanticType>();
    expectTypeOf({
      type: 'reference',
      contextNameField: 'contextName',
      aggregateNameField: 'aggregateName',
    } as const).toMatchTypeOf<QuerySemanticType>();
    const invalid = () => {
      // @ts-expect-error a duration always names its unit.
      const unitless: QuerySemanticType = { type: 'duration' };
      const both: QuerySemanticType = {
        type: 'reference',
        contextName: 'example-service',
        aggregateName: 'product',
        // @ts-expect-error a reference names its aggregate one way, not both.
        contextNameField: 'contextName',
      };
      // @ts-expect-error a fixed reference names its context too.
      const contextless: QuerySemanticType = {
        type: 'reference',
        aggregateName: 'product',
      };
      return [unitless, both, contextless];
    };
    expect(typeof invalid).toBe('function');
  });
});
