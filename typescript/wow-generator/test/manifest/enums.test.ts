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

import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { CodeGenerator, ConsoleLogger } from '../../src/index';
import { analyzeManifest } from '../../src/manifest/analyze';
import type { ManifestDocument } from '../../src/manifest/document';
import {
  BUNDLER_OPTIONS,
  coldDirectory,
  removeDirectories,
  typeCheck,
} from '../support/generation';

const directories: string[] = [];
afterAll(() => removeDirectories(directories));

function makeManifest(
  contexts: readonly Record<string, unknown>[],
  defs: Record<string, unknown>,
): ManifestDocument {
  return {
    format: 1,
    service: { name: 'enum-test' },
    contexts,
    $defs: defs,
  } as unknown as ManifestDocument;
}

describe('typed enum wording keys (#9491)', () => {
  it('collects named, nullable, inline, nested, array, allOf, and inlined-ref string enums while ignoring non-string enums and write-only read fields', () => {
    const manifest = makeManifest(
      [
        {
          name: 'finance',
          aggregates: [
            {
              name: 'sales_billing',
              state: { schema: '#/$defs/finance.sales_billing' },
              commands: [
                {
                  name: 'CreateBilling',
                  schema: '#/$defs/finance.sales_billing.CreateBilling',
                  routes: [{ method: 'POST', path: '/finance/billing' }],
                },
              ],
            },
          ],
        },
        {
          name: 'empty',
          aggregates: [
            {
              name: 'note',
              state: { schema: '#/$defs/empty.note' },
            },
          ],
        },
      ],
      {
        'finance.sales_billing': {
          type: 'object',
          properties: {
            status: { type: 'string', enum: ['PROCESSING', 'COMPLETED'] },
            namedStatus: { $ref: '#/$defs/finance.InvoiceStatus' },
            nullableNamed: { $ref: '#/$defs/finance.NullableMode' },
            afterSales: {
              anyOf: [
                { type: 'null' },
                {
                  type: 'object',
                  properties: {
                    refundStatus: {
                      type: 'string',
                      enum: ['NOT_REQUIRED', 'REFUNDED'],
                    },
                  },
                },
              ],
            },
            tags: {
              type: 'array',
              items: { type: 'string', enum: ['VIP', 'URGENT'] },
            },
            joins: {
              type: 'array',
              items: {
                type: 'object',
                properties: {
                  kind: {
                    oneOf: [
                      { type: 'null' },
                      { type: 'string', enum: ['INNER', 'LEFT'] },
                    ],
                  },
                },
              },
            },
            wrappedBox: { $ref: '#/$defs/finance.Box(java.lang.String)' },
            discriminator: { const: 'BILLING' },
            numericCode: { type: 'integer', enum: [1, 2, 3] },
            emptyEnum: { type: 'string', enum: [] },
            secretKind: {
              type: 'string',
              enum: ['INTERNAL', 'EXTERNAL'],
              writeOnly: true,
            },
          },
          allOf: [
            {
              type: 'object',
              properties: {
                auditLevel: {
                  type: ['string', 'null'],
                  enum: ['LOW', 'HIGH', null],
                },
              },
            },
            { $ref: '#/$defs/finance.InvoiceStatus' },
          ],
        },
        'finance.InvoiceStatus': {
          type: 'string',
          enum: ['PENDING', 'ISSUED'],
        },
        'finance.NullableMode': {
          anyOf: [
            { type: 'null' },
            { type: 'string', enum: ['PROMPT', 'STRICT'] },
          ],
        },
        'finance.Box(java.lang.String)': {
          type: 'object',
          properties: {
            slot: { type: 'string', enum: ['A', 'B'] },
          },
        },
        'finance.sales_billing.CreateBilling': {
          type: 'object',
          properties: {
            source_type: { type: 'string', enum: ['WEB', 'APP'] },
            sourceType: { type: 'string', enum: ['API', 'CLI'] },
            writeOnlyCmdFlag: {
              type: 'string',
              enum: ['FAST', 'SAFE'],
              writeOnly: true,
            },
          },
        },
        'empty.note': {
          type: 'object',
          properties: { text: { type: 'string' } },
        },
      },
    );

    const { model } = analyzeManifest(manifest);
    const finance = model.contexts.find(ctx => ctx.name === 'finance')!;
    const empty = model.contexts.find(ctx => ctx.name === 'empty')!;

    expect(empty.enums).toEqual([]);
    expect(finance.enums).toEqual([
      {
        constant: 'CREATE_BILLING__SOURCE_TYPE',
        key: 'CreateBilling.source_type',
        values: ['WEB', 'APP'],
      },
      {
        constant: 'CREATE_BILLING__SOURCE_TYPE2',
        key: 'CreateBilling.sourceType',
        values: ['API', 'CLI'],
      },
      {
        constant: 'CREATE_BILLING__WRITE_ONLY_CMD_FLAG',
        key: 'CreateBilling.writeOnlyCmdFlag',
        values: ['FAST', 'SAFE'],
      },
      {
        constant: 'INVOICE_STATUS',
        key: 'InvoiceStatus',
        values: ['PENDING', 'ISSUED'],
      },
      {
        constant: 'NULLABLE_MODE',
        key: 'NullableMode',
        values: ['PROMPT', 'STRICT'],
      },
      {
        constant: 'SALES_BILLING_STATE__AFTER_SALES__REFUND_STATUS',
        key: 'SalesBillingState.afterSales.refundStatus',
        values: ['NOT_REQUIRED', 'REFUNDED'],
      },
      {
        constant: 'SALES_BILLING_STATE__AUDIT_LEVEL',
        key: 'SalesBillingState.auditLevel',
        values: ['LOW', 'HIGH'],
      },
      {
        constant: 'SALES_BILLING_STATE__JOINS__KIND',
        key: 'SalesBillingState.joins.kind',
        values: ['INNER', 'LEFT'],
      },
      {
        constant: 'SALES_BILLING_STATE__STATUS',
        key: 'SalesBillingState.status',
        values: ['PROCESSING', 'COMPLETED'],
      },
      {
        constant: 'SALES_BILLING_STATE__TAGS',
        key: 'SalesBillingState.tags',
        values: ['VIP', 'URGENT'],
      },
      {
        constant: 'SALES_BILLING_STATE__WRAPPED_BOX__SLOT',
        key: 'SalesBillingState.wrappedBox.slot',
        values: ['A', 'B'],
      },
    ]);
  });

  it('catches inline-to-named schema refactors at TypeScript compile time', async () => {
    const beforeManifest = makeManifest(
      [
        {
          name: 'finance',
          aggregates: [
            {
              name: 'sales_billing',
              state: { schema: '#/$defs/finance.sales_billing' },
            },
            {
              name: 'pricing_task',
              state: { schema: '#/$defs/finance.pricing_task' },
            },
          ],
        },
      ],
      {
        'finance.sales_billing': {
          type: 'object',
          properties: {
            afterSales: {
              type: 'object',
              properties: {
                refundStatus: {
                  type: 'string',
                  enum: ['NOT_REQUIRED', 'REFUNDED'],
                },
              },
            },
          },
        },
        'finance.pricing_task': {
          type: 'object',
          properties: {
            status: { type: 'string', enum: ['PENDING', 'DONE'] },
          },
        },
      },
    );

    const afterManifest = makeManifest(
      [
        {
          name: 'finance',
          aggregates: [
            {
              name: 'sales_billing',
              state: { schema: '#/$defs/finance.sales_billing' },
            },
            {
              name: 'pricing_task',
              state: { schema: '#/$defs/finance.pricing_task' },
            },
          ],
        },
      ],
      {
        'finance.sales_billing': {
          type: 'object',
          properties: {
            afterSales: { $ref: '#/$defs/finance.SalesBillingAfterSale' },
          },
        },
        'finance.SalesBillingAfterSale': {
          type: 'object',
          properties: {
            refundStatus: {
              type: 'string',
              enum: ['NOT_REQUIRED', 'REFUNDED'],
            },
          },
        },
        'finance.pricing_task': {
          type: 'object',
          properties: {
            status: { $ref: '#/$defs/finance.TaskStatus' },
          },
        },
        'finance.TaskStatus': {
          type: 'string',
          enum: ['PENDING', 'DONE'],
        },
      },
    );

    const consumerCode = `import { FinanceEnumWordingKeys, type FinanceEnumWordingKey } from './index.js';
export const refundKey: FinanceEnumWordingKey = 'SalesBillingState.afterSales.refundStatus';
export const refundConst: FinanceEnumWordingKey = FinanceEnumWordingKeys.SALES_BILLING_STATE__AFTER_SALES__REFUND_STATUS;
export const taskKey: FinanceEnumWordingKey = 'PricingTaskState.status';
export const taskConst: FinanceEnumWordingKey = FinanceEnumWordingKeys.PRICING_TASK_STATE__STATUS;
`;

    const beforeDir = coldDirectory('enum-refactor-before', directories);
    const beforeSpec = join(beforeDir, 'manifest.json');
    const beforeOut = join(beforeDir, 'gen');
    writeFileSync(beforeSpec, JSON.stringify(beforeManifest), 'utf8');
    await new CodeGenerator({
      inputPath: beforeSpec,
      outputDir: beforeOut,
      logger: new ConsoleLogger({ level: 'quiet' }),
    }).generate();
    writeFileSync(join(beforeOut, 'consumer.ts'), consumerCode, 'utf8');
    expect(typeCheck(beforeOut, BUNDLER_OPTIONS)).toEqual([]);

    const afterDir = coldDirectory('enum-refactor-after', directories);
    const afterSpec = join(afterDir, 'manifest.json');
    const afterOut = join(afterDir, 'gen');
    writeFileSync(afterSpec, JSON.stringify(afterManifest), 'utf8');
    await new CodeGenerator({
      inputPath: afterSpec,
      outputDir: afterOut,
      logger: new ConsoleLogger({ level: 'quiet' }),
    }).generate();
    writeFileSync(join(afterOut, 'consumer.ts'), consumerCode, 'utf8');
    const diagnostics = typeCheck(afterOut, BUNDLER_OPTIONS);
    expect(diagnostics.length).toBeGreaterThanOrEqual(4);

    // Updated consumer referencing refactored keys compiles cleanly.
    writeFileSync(
      join(afterOut, 'consumer.ts'),
      `import { FinanceEnumWordingKeys, type FinanceEnumWordingKey } from './index.js';
export const refundKey: FinanceEnumWordingKey = 'SalesBillingAfterSale.refundStatus';
export const refundConst: FinanceEnumWordingKey = FinanceEnumWordingKeys.SALES_BILLING_AFTER_SALE__REFUND_STATUS;
export const taskKey: FinanceEnumWordingKey = 'TaskStatus';
export const taskConst: FinanceEnumWordingKey = FinanceEnumWordingKeys.TASK_STATUS;
`,
      'utf8',
    );
    expect(typeCheck(afterOut, BUNDLER_OPTIONS)).toEqual([]);
  }, 30000);

  it('omits enums.ts when a context has no enums and avoids collisions with $defs named <Context>EnumWordingKey(s)', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'wow-gen-enums-edge-'));
    const spec = join(dir, 'manifest.json');
    const out = join(dir, 'out');
    const manifest = makeManifest(
      [
        {
          name: 'shop',
          aggregates: [
            {
              name: 'item',
              state: { schema: '#/$defs/shop.item' },
            },
          ],
        },
        {
          name: 'plain',
          aggregates: [
            {
              name: 'memo',
              state: { schema: '#/$defs/plain.memo' },
            },
          ],
        },
      ],
      {
        'shop.item': {
          type: 'object',
          properties: {
            key: { $ref: '#/$defs/shop.ShopEnumWordingKey' },
            keys: { $ref: '#/$defs/shop.ShopEnumWordingKeys' },
            status: { type: 'string', enum: ['OPEN', 'CLOSED'] },
          },
        },
        'shop.ShopEnumWordingKey': {
          type: 'object',
          properties: { id: { type: 'string' } },
        },
        'shop.ShopEnumWordingKeys': {
          type: 'object',
          properties: { count: { type: 'integer' } },
        },
        'plain.memo': {
          type: 'object',
          properties: { body: { type: 'string' } },
        },
      },
    );
    writeFileSync(spec, JSON.stringify(manifest), 'utf8');
    try {
      const result = await new CodeGenerator({
        inputPath: spec,
        outputDir: out,
        logger: new ConsoleLogger({ level: 'quiet' }),
      }).generate();

      expect(result.files.some(file => file.endsWith('/shop/enums.ts'))).toBe(
        true,
      );
      expect(result.files.some(file => file.endsWith('/plain/enums.ts'))).toBe(
        false,
      );
      const enumsSource = readFileSync(join(out, 'shop/enums.ts'), 'utf8');
      expect(enumsSource).toContain('export const ShopEnumWordingKeys = {');
      expect(enumsSource).toContain("ITEM_STATE__STATUS: 'ItemState.status',");
      expect(enumsSource).toContain('export type ShopEnumWordingKey =');
      expect(typeCheck(out, BUNDLER_OPTIONS)).toEqual([]);
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });
});
