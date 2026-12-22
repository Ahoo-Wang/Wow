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

import { readdirSync, readFileSync } from 'node:fs';
import { join, relative } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { analyzeManifest } from '../../src/manifest/analyze';
import type { ManifestDocument } from '../../src/manifest/document';
import { generateCold, removeDirectories } from '../support/generation';

const directories: string[] = [];
afterAll(() => removeDirectories(directories));

function readAllFiles(root: string): Record<string, string> {
  const result: Record<string, string> = {};
  const walk = (dir: string) => {
    for (const entry of readdirSync(dir, { withFileTypes: true }).sort((a, b) =>
      a.name.localeCompare(b.name),
    )) {
      const full = join(dir, entry.name);
      if (entry.isDirectory()) {
        walk(full);
      } else if (entry.isFile() && entry.name !== '.wow-generator.json') {
        result[relative(root, full).replace(/\\/g, '/')] = readFileSync(
          full,
          'utf8',
        );
      }
    }
  };
  walk(root);
  return result;
}

function bankManifest(pkg: string): ManifestDocument {
  return {
    format: 1,
    service: { name: 'bank-service' },
    contexts: [
      {
        name: 'bank',
        aggregates: [
          {
            name: 'account',
            state: { schema: '#/$defs/bank.account' },
            snapshot: { enabled: true },
            commands: [
              {
                name: 'Deposit',
                aliases: [],
                schema: '#/$defs/bank.account.Deposit',
                creation: 'required',
                routes: [
                  { method: 'POST', path: '/bank/account/{id}/deposit' },
                ],
              },
            ],
            events: [
              {
                name: 'Deposited',
                aliases: [],
                revision: 1,
                schema: '#/$defs/bank.account.Deposited',
              },
            ],
            queries: [
              {
                model: 'snapshot',
                routes: [
                  { method: 'POST', path: '/bank/account/snapshot/query' },
                ],
              },
            ],
          },
        ],
        subscriptions: [],
        published: [],
        errors: [],
      },
    ],
    errors: [],
    $defs: {
      'bank.account': {
        type: 'object',
        properties: {
          balance: { type: 'integer', format: 'int32' },
          lastNote: {
            anyOf: [{ type: 'null' }, { $ref: '#/$defs/bank.Note' }],
          },
        },
        required: ['balance'],
        'x-wow-class': `${pkg}.AccountState`,
      },
      'bank.account.Deposit': {
        type: 'object',
        properties: {
          amount: { type: 'integer', format: 'int32' },
          note: { $ref: '#/$defs/bank.Note' },
        },
        required: ['amount', 'note'],
        'x-wow-class': `${pkg}.Deposit`,
      },
      'bank.account.Deposited': {
        type: 'object',
        properties: {
          amount: { type: 'integer', format: 'int32' },
          note: { $ref: '#/$defs/bank.Note' },
        },
        required: ['amount', 'note'],
        'x-wow-class': `${pkg}.Deposited`,
      },
      'bank.Note': {
        type: 'object',
        properties: { text: { type: 'string' } },
        required: ['text'],
        'x-wow-class': `${pkg}.Note`,
      },
    },
  };
}

describe('neutral $defs keys (#8552)', () => {
  it('moving classes to another package leaves generated TypeScript byte-for-byte identical', async () => {
    const first = await generateCold(bankManifest('com.acme.v1'), directories);
    const second = await generateCold(bankManifest('io.other.v2'), directories);
    expect(first.errors).toEqual([]);
    expect(second.errors).toEqual([]);
    const firstFiles = readAllFiles(first.output);
    const secondFiles = readAllFiles(second.output);
    expect(secondFiles).toEqual(firstFiles);
    const allText = Object.values(firstFiles).join('\n');
    expect(allText).not.toContain('com.acme.v1');
    expect(allText).not.toContain('io.other.v2');
    expect(allText).toContain('export interface AccountState');
  });

  it('names aggregate states <Aggregate>State and disambiguates across contexts', () => {
    const manifest: ManifestDocument = {
      format: 1,
      service: { name: 'multi' },
      contexts: [
        {
          name: 'shop',
          aggregates: [
            {
              name: 'order',
              state: { schema: '#/$defs/shop.order' },
              snapshot: { enabled: true },
              commands: [],
              events: [],
              queries: [],
            },
            {
              name: 'view_preferences',
              state: { schema: '#/$defs/shop.view_preferences' },
              snapshot: { enabled: true },
              commands: [],
              events: [],
              queries: [],
            },
          ],
          subscriptions: [],
          published: [],
          errors: [],
        },
        {
          name: 'billing',
          aggregates: [
            {
              name: 'order',
              state: { schema: '#/$defs/billing.order' },
              snapshot: { enabled: true },
              commands: [],
              events: [],
              queries: [],
            },
          ],
          subscriptions: [],
          published: [],
          errors: [],
        },
      ],
      errors: [],
      $defs: {
        'shop.order': {
          type: 'object',
          properties: { id: { type: 'string' } },
        },
        'shop.view_preferences': {
          type: 'object',
          properties: { theme: { type: 'string' } },
        },
        'billing.order': {
          type: 'object',
          properties: { total: { type: 'integer', format: 'int32' } },
        },
      },
    };
    const analyzed = analyzeManifest(manifest);
    const shop = analyzed.model.contexts.find(c => c.name === 'shop')!;
    const billing = analyzed.model.contexts.find(c => c.name === 'billing')!;
    expect(
      shop.aggregates.find(a => a.name === 'view_preferences')?.stateType,
    ).toBe('ViewPreferencesState');
    expect(shop.aggregates.find(a => a.name === 'order')?.stateType).toBe(
      'ShopOrderState',
    );
    expect(billing.aggregates.find(a => a.name === 'order')?.stateType).toBe(
      'BillingOrderState',
    );
  });

  it('declares one type for a command or an event two aggregates share, without doubled aggregate prefixes (#8671)', async () => {
    const manifest: ManifestDocument = {
      format: 1,
      service: { name: 'infra-service' },
      contexts: [
        {
          name: 'infra',
          aggregates: [
            {
              name: 'purchase_contract_template',
              state: { schema: '#/$defs/infra.purchase_contract_template' },
              snapshot: { enabled: true },
              commands: [
                {
                  name: 'CreateContractTemplate',
                  aliases: [],
                  schema:
                    '#/$defs/infra.purchase_contract_template.CreateContractTemplate',
                  creation: 'required',
                  routes: [
                    {
                      method: 'POST',
                      path: '/infra/purchase_contract_template',
                    },
                  ],
                },
                {
                  name: 'ApprovePurchaseTemplate',
                  aliases: [],
                  schema:
                    '#/$defs/infra.purchase_contract_template.ApprovePurchaseTemplate',
                  creation: 'none',
                  routes: [
                    {
                      method: 'POST',
                      path: '/infra/purchase_contract_template/{id}/approve_purchase_template',
                    },
                  ],
                },
                {
                  name: 'Archive',
                  aliases: [],
                  schema: '#/$defs/infra.purchase_contract_template.Archive',
                  creation: 'none',
                  routes: [
                    {
                      method: 'POST',
                      path: '/infra/purchase_contract_template/{id}/archive',
                    },
                  ],
                },
              ],
              events: [
                {
                  name: 'ContractTemplateCreated',
                  aliases: [],
                  revision: 1,
                  schema:
                    '#/$defs/infra.purchase_contract_template.ContractTemplateCreated',
                },
              ],
              queries: [],
            },
            {
              name: 'sales_contract_template',
              state: { schema: '#/$defs/infra.sales_contract_template' },
              snapshot: { enabled: true },
              commands: [
                {
                  name: 'CreateContractTemplate',
                  aliases: [],
                  schema:
                    '#/$defs/infra.sales_contract_template.CreateContractTemplate',
                  creation: 'required',
                  routes: [
                    {
                      method: 'POST',
                      path: '/infra/sales_contract_template',
                    },
                  ],
                },
                {
                  name: 'Archive',
                  aliases: [],
                  schema: '#/$defs/infra.sales_contract_template.Archive',
                  creation: 'none',
                  routes: [
                    {
                      method: 'POST',
                      path: '/infra/sales_contract_template/{id}/archive',
                    },
                  ],
                },
              ],
              events: [
                {
                  name: 'ContractTemplateCreated',
                  aliases: [],
                  revision: 1,
                  schema:
                    '#/$defs/infra.sales_contract_template.ContractTemplateCreated',
                },
              ],
              queries: [],
            },
          ],
          subscriptions: [],
          published: [],
          errors: [],
        },
      ],
      errors: [],
      $defs: {
        'infra.purchase_contract_template': {
          type: 'object',
          properties: { name: { type: 'string' } },
          required: ['name'],
        },
        'infra.sales_contract_template': {
          type: 'object',
          properties: { name: { type: 'string' } },
          required: ['name'],
        },
        'infra.purchase_contract_template.CreateContractTemplate': {
          type: 'object',
          properties: { name: { type: 'string' } },
          required: ['name'],
        },
        'infra.purchase_contract_template.ContractTemplateCreated': {
          type: 'object',
          properties: { name: { type: 'string' } },
          required: ['name'],
        },
        'infra.sales_contract_template.CreateContractTemplate': {
          type: 'object',
          properties: { name: { type: 'string' } },
          required: ['name'],
        },
        'infra.sales_contract_template.ContractTemplateCreated': {
          type: 'object',
          properties: { name: { type: 'string' } },
          required: ['name'],
        },
        'infra.purchase_contract_template.ApprovePurchaseTemplate': {
          type: 'object',
          properties: { approver: { type: 'string' } },
          required: ['approver'],
        },
        'infra.purchase_contract_template.Archive': {
          type: 'object',
          properties: { reason: { type: 'string' } },
          required: ['reason'],
        },
        'infra.sales_contract_template.Archive': {
          type: 'object',
          properties: { note: { type: 'string' } },
          required: ['note'],
        },
      },
    };

    const analyzed = analyzeManifest(manifest);
    const infra = analyzed.model.contexts[0];
    const purchase = infra.aggregates.find(
      a => a.name === 'purchase_contract_template',
    )!;
    const sales = infra.aggregates.find(
      a => a.name === 'sales_contract_template',
    )!;

    expect(
      purchase.commands.find(c => c.name === 'CreateContractTemplate')
        ?.bodyType,
    ).toBe('CreateContractTemplate');
    expect(
      sales.commands.find(c => c.name === 'CreateContractTemplate')?.bodyType,
    ).toBe('CreateContractTemplate');
    expect(
      purchase.events.find(e => e.name === 'ContractTemplateCreated')?.type,
    ).toBe('ContractTemplateCreated');
    expect(
      sales.events.find(e => e.name === 'ContractTemplateCreated')?.type,
    ).toBe('ContractTemplateCreated');
    expect(
      purchase.commands.find(c => c.name === 'ApprovePurchaseTemplate')
        ?.bodyType,
    ).toBe('ApprovePurchaseTemplate');
    expect(purchase.commands.find(c => c.name === 'Archive')?.bodyType).toBe(
      'PurchaseContractTemplateArchive',
    );
    expect(sales.commands.find(c => c.name === 'Archive')?.bodyType).toBe(
      'SalesContractTemplateArchive',
    );

    const generated = await generateCold(manifest, directories);
    expect(generated.errors).toEqual([]);
    const files = readAllFiles(generated.output);
    const typesFile = files['infra/types.ts'];
    expect(typesFile).toContain('export interface CreateContractTemplate');
    expect(typesFile).toContain('export interface ContractTemplateCreated');
    expect(typesFile).not.toContain(
      'PurchaseContractTemplateContractTemplateCreated',
    );
    expect(typesFile).not.toContain(
      'SalesContractTemplateCreateContractTemplate',
    );
  });
});
