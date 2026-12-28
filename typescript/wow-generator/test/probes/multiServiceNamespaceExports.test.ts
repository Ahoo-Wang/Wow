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
 * Probes for issue #11541:
 * 1. Multi-service consumers re-exporting separate generated directories hit
 *    TS2308 collisions on schema rev 3 lifted `$defs` names (`Status`,
 *    `Priority`, `Money`); `--namespace-exports` / `namespaceExports: true`
 *    scopes each context under `export * as <Context> from './<context>/index.js'`
 *    in the root `index.ts` so shared barrels compile cleanly under both
 *    `bundler` and `NodeNext`.
 * 2. `--emit-schemas` / `emitSchemas: true` emits typed `$defs` enum keys and
 *    value helpers (`<Context>EnumDefKeys`, `<Context>EnumDefKey`,
 *    `<Context>EnumValue<K>`) so UI label maps retain compile-time validation
 *    after `<context>/enums.ts` removal (#11406).
 */

import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { Project } from 'ts-morph';
import { afterAll, describe, expect, it } from 'vitest';
import { EXIT_CODES } from '../../src/api/errors';
import { runGenerate } from '../../src/cli/runGenerate';
import { CodeGenerator } from '../../src/pipeline/codeGenerator';
import { PROJECT_SEAM } from '../../src/pipeline/seams';
import {
  BUNDLER_OPTIONS,
  coldDirectory,
  NODE_NEXT_OPTIONS,
  recordingLogger,
  removeDirectories,
  typeCheck,
} from '../support/generation';
import { schema } from '../support/manifestProbes';

const directories: string[] = [];
afterAll(() => removeDirectories(directories));

function orderingManifest() {
  return {
    format: 1,
    service: { name: 'ordering-service' },
    contexts: [
      {
        name: 'eshop-ordering',
        aggregates: [
          {
            name: 'order',
            state: { schema: schema('eshop-ordering.order') },
            commands: [
              {
                name: 'SubmitOrder',
                schema: schema('eshop-ordering.order.SubmitOrder'),
                creation: 'required',
                routes: [{ method: 'POST', path: '/eshop-ordering/order' }],
              },
            ],
            events: [],
          },
        ],
      },
    ],
    $defs: {
      'eshop-ordering.order': {
        type: 'object',
        properties: {
          status: { $ref: schema('eshop-ordering.Status') },
          priority: { $ref: schema('eshop-ordering.Priority') },
          total: { $ref: schema('eshop-ordering.Money') },
        },
        required: ['status', 'priority', 'total'],
      },
      'eshop-ordering.order.SubmitOrder': {
        type: 'object',
        properties: {
          priority: { $ref: schema('eshop-ordering.Priority') },
          total: { $ref: schema('eshop-ordering.Money') },
        },
        required: ['priority', 'total'],
      },
      'eshop-ordering.Status': {
        type: 'string',
        enum: ['SUBMITTED', 'PAID', 'CANCELLED'],
      },
      'eshop-ordering.Priority': {
        type: 'string',
        enum: ['LOW', 'HIGH'],
      },
      'eshop-ordering.Money': {
        type: 'object',
        properties: {
          amount: { type: 'string', format: 'decimal' },
          currency: { type: 'string' },
        },
        required: ['amount', 'currency'],
      },
    },
  };
}

function paymentManifest() {
  return {
    format: 1,
    service: { name: 'payment-service' },
    contexts: [
      {
        name: 'eshop-payment',
        aggregates: [
          {
            name: 'payment',
            state: { schema: schema('eshop-payment.payment') },
            commands: [
              {
                name: 'RequestPayment',
                schema: schema('eshop-payment.payment.RequestPayment'),
                creation: 'required',
                routes: [{ method: 'POST', path: '/eshop-payment/payment' }],
              },
            ],
            events: [],
          },
        ],
      },
    ],
    $defs: {
      'eshop-payment.payment': {
        type: 'object',
        properties: {
          status: { $ref: schema('eshop-payment.Status') },
          priority: { $ref: schema('eshop-payment.Priority') },
          amount: { $ref: schema('eshop-payment.Money') },
        },
        required: ['status', 'priority', 'amount'],
      },
      'eshop-payment.payment.RequestPayment': {
        type: 'object',
        properties: {
          priority: { $ref: schema('eshop-payment.Priority') },
          amount: { $ref: schema('eshop-payment.Money') },
        },
        required: ['priority', 'amount'],
      },
      'eshop-payment.Status': {
        type: 'string',
        enum: ['PENDING', 'SUCCEEDED', 'FAILED'],
      },
      'eshop-payment.Priority': {
        type: 'string',
        enum: ['NORMAL', 'URGENT'],
      },
      'eshop-payment.Money': {
        type: 'object',
        properties: {
          cents: { type: 'integer' },
          currency: { type: 'string' },
        },
        required: ['cents', 'currency'],
      },
    },
  };
}

let sharedProject: Project | undefined;

async function generateInto(
  manifestDoc: unknown,
  inputFile: string,
  outputDir: string,
  extra: {
    namespaceExports?: boolean;
    emitSchemas?: boolean;
    check?: boolean;
  } = {},
) {
  writeFileSync(inputFile, JSON.stringify(manifestDoc));
  sharedProject ??= new Project({ skipAddingFilesFromTsConfig: true });
  const logger = recordingLogger();
  const errors: string[] = [];
  logger.error = (message: string) => {
    errors.push(message);
  };
  try {
    const exitCode = await runGenerate(
      {
        input: inputFile,
        output: outputDir,
        quiet: true,
        ...extra,
      },
      logger,
      { [PROJECT_SEAM]: sharedProject },
    );
    return { exitCode, logger, errors };
  } finally {
    sharedProject
      .getSourceFiles()
      .forEach(sourceFile => sharedProject!.removeSourceFile(sourceFile));
  }
}

describe('multi-service namespace exports and typed $defs enum keys (#11541)', () => {
  it('prevents TS2308 re-export collisions across multi-service barrels when namespaceExports is enabled', async () => {
    // 1. Confirm default flat barrels reproduce TS2308 when re-exported together.
    const flatDir = coldDirectory('multi-flat', directories);
    const flatOrdering = await generateInto(
      orderingManifest(),
      join(flatDir, 'ordering.json'),
      join(flatDir, 'generated', 'ordering'),
    );
    const flatPayment = await generateInto(
      paymentManifest(),
      join(flatDir, 'payment.json'),
      join(flatDir, 'generated', 'payment'),
    );
    expect(flatOrdering.exitCode).toBe(EXIT_CODES.success);
    expect(flatPayment.exitCode).toBe(EXIT_CODES.success);
    writeFileSync(
      join(flatDir, 'generated', 'index.ts'),
      "export * from './ordering/index.js';\nexport * from './payment/index.js';\n",
    );
    const flatDiagnostics = typeCheck(flatDir, BUNDLER_OPTIONS);
    expect(flatDiagnostics.some(d => d.includes('TS2308'))).toBe(true);

    // 2. With namespaceExports enabled, each service root index scopes its context.
    const nsDir = coldDirectory('multi-ns', directories);
    const orderingInput = join(nsDir, 'ordering.json');
    const paymentInput = join(nsDir, 'payment.json');
    const orderingOut = join(nsDir, 'generated', 'ordering');
    const paymentOut = join(nsDir, 'generated', 'payment');

    const nsOrdering = await generateInto(
      orderingManifest(),
      orderingInput,
      orderingOut,
      { namespaceExports: true },
    );
    const nsPayment = await generateInto(
      paymentManifest(),
      paymentInput,
      paymentOut,
      { namespaceExports: true },
    );
    expect(nsOrdering.exitCode).toBe(EXIT_CODES.success);
    expect(nsPayment.exitCode).toBe(EXIT_CODES.success);

    expect(readFileSync(join(orderingOut, 'index.ts'), 'utf8')).toContain(
      "export * as EshopOrdering from './eshop-ordering/index.js';",
    );
    expect(readFileSync(join(paymentOut, 'index.ts'), 'utf8')).toContain(
      "export * as EshopPayment from './eshop-payment/index.js';",
    );
    // Subdirectory indexes keep flat re-exports.
    expect(
      readFileSync(join(orderingOut, 'eshop-ordering', 'index.ts'), 'utf8'),
    ).toContain("export * from './types.js';");

    // --check verifies the namespaced output deterministically.
    const checkResult = await generateInto(
      orderingManifest(),
      orderingInput,
      orderingOut,
      { namespaceExports: true, check: true },
    );
    expect(checkResult.exitCode).toBe(EXIT_CODES.success);

    writeFileSync(
      join(nsDir, 'generated', 'index.ts'),
      "export * from './ordering/index.js';\nexport * from './payment/index.js';\n",
    );
    writeFileSync(
      join(nsDir, 'consumer.ts'),
      `import { Fetcher } from '@ahoo-wang/fetcher';
import { EshopOrdering, EshopPayment } from './generated/index.js';

const orderStatus: EshopOrdering.Status = 'SUBMITTED';
const paymentStatus: EshopPayment.Status = 'SUCCEEDED';
const orderPriority: EshopOrdering.Priority = 'HIGH';
const paymentPriority: EshopPayment.Priority = 'URGENT';

// @ts-expect-error payment status is not an ordering status
const wrongStatus: EshopOrdering.Status = paymentStatus;

const fetcher = new Fetcher({ baseURL: 'http://localhost:8080' });
const orderingClient = new EshopOrdering.EshopOrderingClient({ fetcher });
const paymentClient = new EshopPayment.EshopPaymentClient({ fetcher });

export {
  orderStatus,
  paymentStatus,
  orderPriority,
  paymentPriority,
  wrongStatus,
  orderingClient,
  paymentClient,
};
`,
    );

    expect(typeCheck(nsDir, BUNDLER_OPTIONS)).toEqual([]);
    expect(typeCheck(nsDir, NODE_NEXT_OPTIONS)).toEqual([]);
  });

  it('disambiguates colliding context namespace identifiers within a single multi-context Manifest', async () => {
    const dir = coldDirectory('multi-ctx-ns', directories);
    const input = join(dir, 'manifest.json');
    const output = join(dir, 'generated');
    // Both `a-1` and `a1` are valid context names whose PascalCase contextTypeName is `A1`.
    const multiContextManifest = {
      format: 1,
      service: { name: 'combined-service' },
      contexts: [
        {
          name: 'a-1',
          aggregates: [
            {
              name: 'item',
              state: { schema: schema('a-1.item') },
              commands: [],
              events: [],
            },
          ],
        },
        {
          name: 'a1',
          aggregates: [
            {
              name: 'item',
              state: { schema: schema('a1.item') },
              commands: [],
              events: [],
            },
          ],
        },
      ],
      $defs: {
        'a-1.item': {
          type: 'object',
          properties: { status: { $ref: schema('a-1.Status') } },
        },
        'a-1.Status': { type: 'string', enum: ['A', 'B'] },
        'a1.item': {
          type: 'object',
          properties: { status: { $ref: schema('a1.Status') } },
        },
        'a1.Status': { type: 'string', enum: ['X', 'Y'] },
      },
    };
    const result = await generateInto(multiContextManifest, input, output, {
      namespaceExports: true,
    });
    expect(result.exitCode).toBe(EXIT_CODES.success);
    const rootIndex = readFileSync(join(output, 'index.ts'), 'utf8');
    expect(rootIndex).toContain("export * as A1 from './a-1/index.js';");
    expect(rootIndex).toContain("export * as A12 from './a1/index.js';");
    expect(typeCheck(dir, BUNDLER_OPTIONS)).toEqual([]);
    expect(typeCheck(dir, NODE_NEXT_OPTIONS)).toEqual([]);
  });

  it('emits compile-time checked $defs enum keys and value types in schemas.ts, including empty contexts and colliding $defs names', async () => {
    const dir = coldDirectory('typed-enum-keys', directories);
    const input = join(dir, 'manifest.json');
    const output = join(dir, 'generated');
    const manifestWithEnumsAndEmpty = {
      format: 1,
      service: { name: 'enum-keys-service' },
      contexts: [
        ...orderingManifest().contexts,
        {
          name: 'empty-ctx',
          aggregates: [],
        },
      ],
      $defs: {
        ...orderingManifest().$defs,
        // Adversarial $defs type whose simple name would otherwise collide with
        // <Context>EnumDefKey in <context>/index.ts when emitSchemas is true.
        'eshop-ordering.order': {
          type: 'object',
          properties: {
            status: { $ref: schema('eshop-ordering.Status') },
            priority: { $ref: schema('eshop-ordering.Priority') },
            total: { $ref: schema('eshop-ordering.Money') },
            extra: { $ref: schema('eshop-ordering.EshopOrderingEnumDefKey') },
          },
          required: ['status', 'priority', 'total'],
        },
        'eshop-ordering.EshopOrderingEnumDefKey': {
          type: 'object',
          properties: { note: { type: 'string' } },
        },
      },
    };

    writeFileSync(input, JSON.stringify(manifestWithEnumsAndEmpty));
    const gen = new CodeGenerator({
      inputPath: input,
      outputDir: output,
      emitSchemas: true,
      namespaceExports: true,
      logger: recordingLogger(),
    });
    const generated = await gen.generate();
    expect(generated.warnings).toBe(0);

    const orderingSchemas = readFileSync(
      join(output, 'eshop-ordering', 'schemas.ts'),
      'utf8',
    );
    expect(orderingSchemas).toContain('export const EshopOrderingEnumDefKeys');
    expect(orderingSchemas).toContain('export type EshopOrderingEnumDefKey');
    expect(orderingSchemas).toContain('export type EshopOrderingEnumValue');

    writeFileSync(
      join(dir, 'consumer.ts'),
      `import { EshopOrdering, EmptyCtx } from './generated/index.js';

const keys: readonly ('eshop-ordering.Priority' | 'eshop-ordering.Status')[] =
  EshopOrdering.EshopOrderingEnumDefKeys;

type EnumLabelMap = {
  [K in EshopOrdering.EshopOrderingEnumDefKey]: Record<
    EshopOrdering.EshopOrderingEnumValue<K>,
    string
  >;
};

const labels: EnumLabelMap = {
  'eshop-ordering.Priority': {
    LOW: 'Low',
    HIGH: 'High',
  },
  'eshop-ordering.Status': {
    SUBMITTED: 'Submitted',
    PAID: 'Paid',
    CANCELLED: 'Cancelled',
  },
};

// @ts-expect-error legacy dotted Aggregate.field keys are rejected at compile time
const legacyKey: EshopOrdering.EshopOrderingEnumDefKey = 'OrderState.status';

// @ts-expect-error non-enum $defs keys are rejected at compile time
const objectKey: EshopOrdering.EshopOrderingEnumDefKey = 'eshop-ordering.Money';

// @ts-expect-error unknown enum value is rejected at compile time
const badValue: EshopOrdering.EshopOrderingEnumValue<'eshop-ordering.Status'> = 'UNKNOWN';

const emptyKeys: readonly [] = EmptyCtx.EmptyCtxEnumDefKeys;
type EmptyKey = EmptyCtx.EmptyCtxEnumDefKey;
type EmptyVal = EmptyCtx.EmptyCtxEnumValue<never>;

export { keys, labels, legacyKey, objectKey, badValue, emptyKeys };
export type { EmptyKey, EmptyVal };
`,
    );

    expect(typeCheck(dir, BUNDLER_OPTIONS)).toEqual([]);
    expect(typeCheck(dir, NODE_NEXT_OPTIONS)).toEqual([]);
  });

  it('types the labels of a numeric enum and of one that lists null by the values that can key them', async () => {
    const dir = coldDirectory('enum-value-kinds', directories);
    const { exitCode } = await generateInto(
      {
        format: 1,
        contexts: [
          {
            name: 'shop',
            aggregates: [
              { name: 'order', state: { schema: schema('shop.order') } },
            ],
          },
        ],
        $defs: {
          'shop.order': {
            type: 'object',
            properties: {
              level: { $ref: schema('shop.Level') },
              grade: { $ref: schema('shop.Grade') },
            },
          },
          'shop.Level': { type: 'integer', enum: [1, 2] },
          'shop.Grade': { type: ['string', 'null'], enum: ['A', 'B', null] },
        },
      },
      join(dir, 'manifest.json'),
      join(dir, 'generated'),
      { emitSchemas: true },
    );
    expect(exitCode).toBe(EXIT_CODES.success);
    writeFileSync(
      join(dir, 'consumer.ts'),
      `import type { ShopEnumDefKey, ShopEnumValue } from './generated/index.js';

type Labels = { [K in ShopEnumDefKey]: Record<ShopEnumValue<K>, string> };

export const labels: Labels = {
  'shop.Level': { 1: 'Low', 2: 'High' },
  'shop.Grade': { A: 'First', B: 'Second' },
};

export const missing: Labels = {
  'shop.Level': { 1: 'Low', 2: 'High' },
  // @ts-expect-error the label of B is missing
  'shop.Grade': { A: 'First' },
};
`,
    );
    expect(typeCheck(dir, BUNDLER_OPTIONS)).toEqual([]);
    expect(typeCheck(dir, NODE_NEXT_OPTIONS)).toEqual([]);
  });
});
