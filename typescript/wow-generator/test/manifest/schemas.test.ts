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
import { join, resolve } from 'node:path';
import { Project } from 'ts-morph';
import { describe, expect, it } from 'vitest';
import { ModuleSet } from '../../src/emit/moduleBuilder';
import { emitContextSchemas } from '../../src/emitters/manifest/schemas';
import { CodeGenerator, ConsoleLogger } from '../../src/index';
import { runGenerate } from '../../src/cli/runGenerate';

const ORDERING_MANIFEST = resolve(
  __dirname,
  '../manifests/eshop-ordering.json',
);
const SERVICE_ROUTES_MANIFEST = resolve(
  __dirname,
  '../fixtures/service-routes.manifest.json',
);

describe('emitSchemas option for Manifest generation', () => {
  it('does not emit schemas.ts by default', async () => {
    const out = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-off-'));
    try {
      const result = await new CodeGenerator({
        inputPath: ORDERING_MANIFEST,
        outputDir: out,
        logger: new ConsoleLogger({ level: 'quiet' }),
      }).generate();

      expect(result.files.some(file => file.endsWith('/schemas.ts'))).toBe(
        false,
      );
    } finally {
      rmSync(out, { recursive: true, force: true });
    }
  });

  it('emits deterministic machine-readable schemas.ts with reachable $defs and aggregate schemas when enabled', async () => {
    const outA = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-a-'));
    const outB = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-b-'));
    try {
      const first = await new CodeGenerator({
        inputPath: ORDERING_MANIFEST,
        outputDir: outA,
        emitSchemas: true,
        logger: new ConsoleLogger({ level: 'quiet' }),
      }).generate();
      const second = await new CodeGenerator({
        inputPath: ORDERING_MANIFEST,
        outputDir: outB,
        emitSchemas: true,
        logger: new ConsoleLogger({ level: 'quiet' }),
      }).generate();

      const schemasFileA = first.files.find(file =>
        file.endsWith('/eshop-ordering/schemas.ts'),
      );
      const schemasFileB = second.files.find(file =>
        file.endsWith('/eshop-ordering/schemas.ts'),
      );
      expect(schemasFileA).toBeDefined();
      expect(schemasFileB).toBeDefined();

      const contentA = readFileSync(schemasFileA!, 'utf8');
      const contentB = readFileSync(schemasFileB!, 'utf8');
      expect(contentA).toBe(contentB);
      expect(contentA).toContain('export const EshopOrderingSchemas =');
      expect(contentA).toContain('"context": "eshop-ordering"');
      expect(contentA).toContain('"$defs":');
      expect(contentA).toContain('"eshop-ordering.order"');
      expect(contentA).toContain('"SubmitOrder"');
      expect(contentA).toContain('as const;');
    } finally {
      rmSync(outA, { recursive: true, force: true });
      rmSync(outB, { recursive: true, force: true });
    }
  });

  it('supports --emit-schemas and --check via runGenerate CLI', async () => {
    const out = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-cli-'));
    try {
      const code = await runGenerate(
        {
          input: ORDERING_MANIFEST,
          output: out,
          emitSchemas: true,
          quiet: true,
        },
        new ConsoleLogger({ level: 'quiet' }),
      );
      expect(code).toBe(0);

      const checkCode = await runGenerate(
        {
          input: ORDERING_MANIFEST,
          output: out,
          emitSchemas: true,
          check: true,
          quiet: true,
        },
        new ConsoleLogger({ level: 'quiet' }),
      );
      expect(checkCode).toBe(0);
    } finally {
      rmSync(out, { recursive: true, force: true });
    }
  });

  it('emits service routes and transitive array/object $defs when present', async () => {
    const out = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-routes-'));
    try {
      const result = await new CodeGenerator({
        inputPath: SERVICE_ROUTES_MANIFEST,
        outputDir: out,
        emitSchemas: true,
        logger: new ConsoleLogger({ level: 'quiet' }),
      }).generate();

      const schemasFile = result.files.find(file =>
        file.endsWith('/shop/schemas.ts'),
      );
      expect(schemasFile).toBeDefined();
      const content = readFileSync(schemasFile!, 'utf8');
      expect(content).toContain('export const ShopSchemas =');
      expect(content).toContain('"routes":');
      expect(content).toContain('"summary":');
      expect(content).toContain('"replaceNotes":');
      expect(content).toContain('"ping":');
      expect(content).toContain('"sample.Summary":');
      expect(content).toContain('"sample.Note":');
    } finally {
      rmSync(out, { recursive: true, force: true });
    }
  });

  it('preserves command idProperty, event descriptions, and handles omitted optional metadata', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-edge-'));
    const manifestFile = join(dir, 'manifest.json');
    const out = join(dir, 'out');
    const manifest = {
      format: 1,
      service: { name: 'edge-service' },
      contexts: [
        {
          name: 'edge',
          aggregates: [
            {
              name: 'item',
              state: { schema: '#/$defs/edge.item' },
              commands: [
                {
                  name: 'UpsertItem',
                  schema: '#/$defs/edge.item.UpsertItem',
                  idProperty: 'itemId',
                  routes: [{ method: 'POST', path: '/edge/item/upsert' }],
                },
              ],
              events: [
                {
                  name: 'ItemUpserted',
                  schema: '#/$defs/edge.item.ItemUpserted',
                  description: 'Item was upserted.',
                },
              ],
            },
          ],
        },
        {
          name: 'empty',
        },
      ],
      $defs: {
        'edge.item': {
          type: 'object',
          properties: {
            itemId: { type: 'string' },
            status: { $ref: '#/$defs/edge.Status' },
          },
          required: ['itemId'],
        },
        'edge.Status': {
          type: 'string',
          enum: ['OPEN', 'CLOSED'],
          'x-wow-enum-descriptions': {
            OPEN: 'Open item',
            CLOSED: 'Closed item',
          },
        },
        'edge.item.UpsertItem': {
          type: 'object',
          properties: { itemId: { type: 'string' } },
          required: ['itemId'],
        },
        'edge.item.ItemUpserted': {
          type: 'object',
          properties: { itemId: { type: 'string' } },
          required: ['itemId'],
        },
      },
    };
    writeFileSync(manifestFile, JSON.stringify(manifest), 'utf8');
    try {
      const result = await new CodeGenerator({
        inputPath: manifestFile,
        outputDir: out,
        emitSchemas: true,
        logger: new ConsoleLogger({ level: 'quiet' }),
      }).generate();

      const edgeSchemas = readFileSync(
        result.files.find(file => file.endsWith('/edge/schemas.ts'))!,
        'utf8',
      );
      expect(edgeSchemas).toContain('"idProperty": "itemId"');
      expect(edgeSchemas).toContain('"description": "Item was upserted."');
      expect(edgeSchemas).toContain('"x-wow-enum-descriptions"');
      expect(edgeSchemas).toContain('"edge.Status"');
      expect(edgeSchemas).toContain(
        'export const EdgeEnumDefKeys = [\n  "edge.Status"\n] as const;',
      );
      expect(edgeSchemas).toContain(
        'export type EdgeEnumDefKey = (typeof EdgeEnumDefKeys)[number];',
      );
      expect(edgeSchemas).toContain(
        'export type EdgeEnumValue<K extends EdgeEnumDefKey>',
      );

      const emptySchemas = readFileSync(
        result.files.find(file => file.endsWith('/empty/schemas.ts'))!,
        'utf8',
      );
      expect(emptySchemas).toContain('export const EmptySchemas =');
      expect(emptySchemas).toContain('"$defs": {}');
      expect(emptySchemas).not.toContain('"routes":');
      expect(emptySchemas).toContain(
        'export const EmptyEnumDefKeys = [] as const;',
      );
      expect(emptySchemas).toContain(
        'export type EmptyEnumDefKey = (typeof EmptyEnumDefKeys)[number];',
      );
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it('preserves __proto__ keys as computed properties and excludes filtered aggregates (#9889)', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'wow-gen-schemas-proto-'));
    const manifestFile = join(dir, 'manifest.json');
    const out = join(dir, 'out');
    const rawManifestJson =
      '{"format":1,"service":{"name":"proto-service"},"contexts":[{"name":"shop","aggregates":[{"name":"kept","state":{"schema":"#/$defs/shop.kept"},"commands":[{"name":"CreateKept","schema":"#/$defs/shop.kept.CreateKept","routes":[{"method":"POST","path":"/shop/kept"}]}],"events":[]},{"name":"excluded","state":{"schema":"#/$defs/shop.ExcludedOnly"},"commands":[],"events":[]}]}],"$defs":{"shop.kept":{"type":"object","properties":{"__proto__":{"type":"string"}}},"shop.kept.CreateKept":{"type":"object","properties":{"name":{"type":"string"}}},"shop.ExcludedOnly":{"type":"object","properties":{"secret":{"type":"string"}}}}}';
    writeFileSync(manifestFile, rawManifestJson, 'utf8');
    try {
      const result = await new CodeGenerator({
        inputPath: manifestFile,
        outputDir: out,
        emitSchemas: true,
        logger: new ConsoleLogger({ level: 'quiet' }),
      }).generate();

      const content = readFileSync(
        result.files.find(file => file.endsWith('/shop/schemas.ts'))!,
        'utf8',
      );
      expect(content).toContain("['__proto__']:");
      expect(content).not.toContain('"__proto__":');

      // Filtering ContextModel.aggregates excludes unincluded aggregates and their $defs.
      const parsed = JSON.parse(rawManifestJson);
      const project = new Project({ useInMemoryFileSystem: true });
      const modules = new ModuleSet(filePath =>
        project.createSourceFile(`/out/${filePath}`, '', { overwrite: true }),
      );
      emitContextSchemas(
        {
          name: 'shop',
          directory: 'shop',
          typeName: 'Shop',
          aggregates: [{ name: 'kept' }],
        } as never,
        parsed.contexts[0],
        parsed,
        modules,
      );
      modules.build();
      const emitted = project
        .getSourceFileOrThrow('/out/shop/schemas.ts')
        .getFullText();
      expect(emitted).toContain('"kept"');
      expect(emitted).toContain("['__proto__']:");
      expect(emitted).not.toContain('"excluded"');
      expect(emitted).not.toContain('shop.ExcludedOnly');
    } finally {
      rmSync(dir, { recursive: true, force: true });
    }
  });

  it('ignores $ref inside default values and excludes internal commands and their exclusive $defs (#10568)', () => {
    const manifest = {
      format: 1 as const,
      service: { name: 'shop-service' },
      errors: [],
      contexts: [
        {
          name: 'shop',
          subscriptions: [],
          published: [],
          errors: [],
          aggregates: [
            {
              name: 'order',
              state: { schema: '#/$defs/shop.order' },
              snapshot: { enabled: false },
              queries: [],
              commands: [
                {
                  name: 'CreateOrder',
                  aliases: [],
                  creation: 'required',
                  schema: '#/$defs/shop.order.CreateOrder',
                  routes: [{ method: 'POST', path: '/shop/order' }],
                },
                {
                  name: 'wow.lifecycle.DeleteAggregate',
                  aliases: [],
                  creation: 'none',
                  schema: '#/$defs/shop.order.DeleteOrder',
                  system: true,
                  routes: [{ method: 'DELETE', path: '/shop/order/{id}' }],
                },
                {
                  name: 'ReindexOrder',
                  aliases: [],
                  creation: 'none',
                  schema: '#/$defs/shop.order.ReindexOrder',
                  internal: true,
                  routes: [{ method: 'POST', path: '/shop/order/reindex' }],
                },
              ],
              events: [],
            },
          ],
        },
      ],
      $defs: {
        'shop.order': {
          type: 'object',
          properties: {
            note: {
              type: 'object',
              default: { $ref: '#/$defs/shop.DefaultOnly' },
            },
          },
        },
        'shop.order.CreateOrder': {
          type: 'object',
          properties: { id: { type: 'string' } },
        },
        'shop.order.DeleteOrder': {
          type: 'object',
          properties: { reason: { type: 'string' } },
        },
        'shop.order.ReindexOrder': {
          type: 'object',
          properties: {
            detail: { $ref: '#/$defs/shop.InternalOnly' },
          },
        },
        'shop.DefaultOnly': {
          type: 'object',
          properties: { phantom: { type: 'string' } },
        },
        'shop.InternalOnly': {
          type: 'object',
          properties: { secret: { type: 'string' } },
        },
      },
    };
    const project = new Project({ useInMemoryFileSystem: true });
    const modules = new ModuleSet(filePath =>
      project.createSourceFile(`/out/${filePath}`, '', { overwrite: true }),
    );
    emitContextSchemas(
      {
        name: 'shop',
        directory: 'shop',
        typeName: 'Shop',
        aggregates: [{ name: 'order' }],
      } as never,
      manifest.contexts[0],
      manifest,
      modules,
    );
    modules.build();
    const emitted = project
      .getSourceFileOrThrow('/out/shop/schemas.ts')
      .getFullText();

    expect(emitted).toContain('"CreateOrder"');
    expect(emitted).toContain('"shop.order.CreateOrder"');
    expect(emitted).toContain('"wow.lifecycle.DeleteAggregate"');
    expect(emitted).toContain('"shop.order.DeleteOrder"');
    expect(emitted).not.toContain('"shop.DefaultOnly"');
    expect(emitted).not.toContain('"ReindexOrder"');
    expect(emitted).not.toContain('"shop.order.ReindexOrder"');
    expect(emitted).not.toContain('"shop.InternalOnly"');
  });
});
