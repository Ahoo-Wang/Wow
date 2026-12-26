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

/** What a client AI tool reports is what ran: its rows, its outcome, its chart. */

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  AggregationFunction,
  AggregationMetricType,
  AggregationExpressionType,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { GROUPS_HIDDEN } from '../../src/core/groupsHidden.js';
import { createWowClientTools } from '../../src/client/index.js';
import { isSensitiveKey } from '../../src/core/sensitiveKey.js';
import { REDACTED_VALUE, redactToolValue } from '../../src/client/redact.js';
import { runWowToolWithApproval } from '../../src/client.js';
import type { WowTool } from '../../src/core/contract.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

const CALL = () => ({ signal: new AbortController().signal });

describe('#9879 a key is sensitive by its whole words', () => {
  it.each([
    ['password', true],
    ['clientSecret', true],
    ['accessToken', true],
    ['refresh_token', true],
    ['tokenValue', true],
    ['apiKey', true],
    ['x-api-key', true],
    ['API_KEY', true],
    ['confidentialNote', true],
    ['passwd', true],
    ['inputTokens', false],
    ['totalTokens', false],
    ['tokenCount', false],
    ['secretary', false],
    ['secretaryName', false],
    ['confidentialityLevel', false],
    ['customerName', false],
    ['credential', true],
    ['credentials', true],
    ['userCredentials', true],
    ['db_credential', true],
    ['authorization', true],
    ['Authorization', true],
    ['proxyAuthorization', true],
    ['proxy-authorization', true],
    ['privateKey', true],
    ['private_key', true],
    ['PRIVATE_KEY', true],
    ['privatekeys', true],
    ['sshPrivateKey', true],
    ['passphrase', true],
    ['keyPassphrases', true],
    ['pwd', true],
    ['userPwd', true],
    ['user_pwd', true],
    ['dbpwd', true],
    ['passcode', true],
    ['doorPasscodes', true],
    ['authorizedAt', false],
    ['author', false],
    ['privateNote', false],
    ['passage', false],
    ['publicKey', false],
    ['passwords', true],
    ['secrets', true],
    ['clientSecrets', true],
    ['apiKeys', true],
    ['api_keys', true],
    ['accesstoken', true],
    ['ACCESSTOKEN', true],
    ['refreshtoken', true],
    ['clientsecret', true],
    ['secretkey', true],
    ['dbpassword', true],
    ['PASSWORDHASH', true],
    ['apitoken', true],
    ['xapikey', true],
    ['XAPIKey', true],
    ['refreshTokens', true],
    ['accessTokens', true],
    ['tokens', true],
    ['tokenNumber', true],
    ['paymentTokenNumber', true],
    ['token2', true],
    ['max_tokens', false],
    ['outputTokens', false],
    ['tokenizer', false],
    ['tokenUsage', false],
  ])('%s is sensitive: %s', (key, sensitive) => {
    expect(isSensitiveKey(key)).toBe(sensitive);
  });

  afterEach(() => vi.unstubAllGlobals());

  it('still redacts a credential under a run-together or plural key', () => {
    expect(
      redactToolValue({
        state: {
          accesstoken: 'at',
          passwords: ['p1'],
          refreshTokens: ['r1'],
          inputTokens: 12,
        },
      }),
    ).toEqual({
      state: {
        accesstoken: REDACTED_VALUE,
        passwords: REDACTED_VALUE,
        refreshTokens: REDACTED_VALUE,
        inputTokens: 12,
      },
    });
  });

  it('returns an aggregate over inputTokens under its own alias', async () => {
    const descriptor: QueryModelDescriptor = {
      ...TEST_DESCRIPTOR,
      fields: [
        ...TEST_DESCRIPTOR.fields,
        {
          path: 'state.inputTokens',
          aliases: ['inputTokens'],
          types: ['number'],
          kind: 'scalar',
          nullable: false,
          project: true,
          filter: { operators: ['gt'] },
          sort: { paged: true, cursor: false },
          aggregate: {
            groups: [],
            missingKey: false,
            functions: [AggregationFunction.SUM],
            distinctCount: false,
            percentile: false,
            any: false,
            firstLast: false,
            expressionInput: true,
            inMetricFilter: true,
          },
        },
      ],
    };
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query'))
        return jsonResponse(descriptor);
      if (req.method === 'POST' && req.url.endsWith('/query'))
        return jsonResponse({ rows: [{ inputTokens: 1200 }] });
      return new Response(null, { status: 404 });
    });
    const agg = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(tool => tool.name === 'wow_aggregate')!;
    const out = (await agg.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        metrics: [
          {
            type: AggregationMetricType.NUMERIC,
            function: AggregationFunction.SUM,
            expression: {
              type: AggregationExpressionType.FIELD,
              field: 'state.inputTokens',
            },
            alias: 'inputTokens',
          },
        ],
        suggestChart: false,
      },
      CALL(),
    )) as ToolJsonObject;
    expect(out, JSON.stringify(out)).toMatchObject({ ok: true });
    expect((out.rows as ToolJsonObject[])[0].inputTokens).toBe(1200);
    expect(JSON.stringify(out.warnings ?? [])).not.toContain('redacted');
  });
});

describe('#10806 an aggregation says that its source leaves small groups out', () => {
  it.each([true, false])('where it does: %s', async hidesGroups => {
    stubFetch(req => {
      if (req.method === 'GET' && req.url.endsWith('/query'))
        return jsonResponse({
          ...TEST_DESCRIPTOR,
          analysis: {
            ...TEST_DESCRIPTOR.analysis,
            ...(hidesGroups && { hidesGroups }),
          },
        });
      if (req.method === 'POST' && req.url.endsWith('/query'))
        return jsonResponse({ rows: [{ n: 7 }] });
      return new Response(null, { status: 404 });
    });
    const agg = createWowClientTools({
      services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
      defaultService: 'crm',
    }).find(tool => tool.name === 'wow_aggregate')!;
    const out = (await agg.execute(
      {
        target: { kind: 'snapshot', context: 'crm', name: 'customer' },
        metrics: [{ type: AggregationMetricType.COUNT, alias: 'n' }],
      },
      CALL(),
    )) as ToolJsonObject;
    expect(out).toMatchObject({ ok: true, rowCount: 1 });
    expect(JSON.stringify(out).includes(GROUPS_HIDDEN)).toBe(hidesGroups);
  });
});

describe('#9880 executed says whether the tool reported success', () => {
  const tool = (output: ToolJsonObject): WowTool => ({
    name: 'sample_write',
    title: 'Sample write',
    description: 'A write.',
    domain: 'wow',
    safety: 'write',
    parameters: { type: 'object' },
    confirm: 'user',
    risk: 'confirm',
    execute: async () => output,
  });

  it.each([
    [{ ok: false, code: 'forbidden', message: 'No.' }, false, 'forbidden'],
    [
      { ok: false, code: 'stale_confirmation', message: 'Changed.' },
      false,
      'stale_confirmation',
    ],
    [{ ok: true, id: 'x' }, true, undefined],
  ])(
    'a confirmed run of a tool answering %j is ok: %s',
    async (output, ok, errorCode) => {
      const result = await runWowToolWithApproval(tool(output), {}, CALL(), {
        requestApproval: () => 'confirmed',
      });
      expect(result).toMatchObject({ status: 'executed', ok });
      expect(result.status === 'executed' && result.errorCode).toBe(
        errorCode ?? undefined,
      );
    },
  );
});
