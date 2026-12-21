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

import { describe, expect, it, vi } from 'vitest';
import { createWowCommandTool } from '../../src/client/command.js';
import { createWowServiceRouteTool } from '../../src/client/route.js';
import { ServiceRegistry } from '../../src/client/serviceRegistry.js';
import { testFetcher } from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';

describe('client confirmed write tools via defineConfirmedTool', () => {
  it('discards no-callId command and route confirmations locally without re-fetching manifest and aborts early on aborted signal', async () => {
    const registry = new ServiceRegistry({
      crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST },
    });
    const manifestSpy = vi.spyOn(registry, 'getManifestOrUndefined');

    const cmd = createWowCommandTool(registry, {
      enabled: true,
      allowedCommands: ['crm.customer.CreateCustomer'],
    });
    const route = createWowServiceRouteTool(registry, {
      enabled: true,
      allowedRoutes: ['crm:summary'],
      allowWriteMethods: true,
    });

    const signal = new AbortController().signal;
    const cmdArgs = {
      command: 'crm.customer.CreateCustomer',
      body: {
        name: 'Acme',
        tier: 'enterprise',
        creditLimit: '9007199254740995',
        balance: '10.00',
        score: 80,
        active: true,
        tags: ['vip'],
        note: null,
        apiKey: 'k-1',
        meta: { source: 'web' },
      },
    };
    const routeArgs = {
      context: 'crm',
      route: 'summary',
      pathParams: { day: '2026-06-01' },
    };

    const cmdPrompt = await cmd.confirmation!(cmdArgs, { signal });
    expect(cmdPrompt.title).toContain('CreateCustomer');
    const routePrompt = await route.confirmation!(routeArgs, { signal });
    expect(routePrompt.title).toContain('crm:summary');

    const callsBeforeDiscard = manifestSpy.mock.calls.length;
    await cmd.discardConfirmation!(cmdArgs, { signal });
    await route.discardConfirmation!(routeArgs, { signal });
    // No-callId discard must drop the local tracked key without re-running manifest resolution
    expect(manifestSpy.mock.calls.length).toBe(callsBeforeDiscard);

    // Discarded confirmations must be rejected as stale_confirmation
    expect(
      await cmd.execute(cmdArgs, { signal, confirmedAt: Date.now() + 10 }),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });
    expect(
      await route.execute(routeArgs, { signal, confirmedAt: Date.now() + 10 }),
    ).toMatchObject({ ok: false, code: 'stale_confirmation' });

    // Pre-aborted signals fail closed immediately with code: 'aborted'
    const aborted = new AbortController();
    aborted.abort();
    expect(
      await cmd.execute(cmdArgs, {
        signal: aborted.signal,
        confirmedAt: Date.now(),
      }),
    ).toMatchObject({ ok: false, code: 'aborted' });
    expect(
      await route.execute(routeArgs, {
        signal: aborted.signal,
        confirmedAt: Date.now(),
      }),
    ).toMatchObject({ ok: false, code: 'aborted' });
  });
});
