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

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  FrameworkErrorCodes,
  WowProblemError,
  type Manifest,
} from '@ahoo-wang/wow-client';
import { createWowClientTools } from '../../src/client.js';
import { SentWrites } from '../../src/client/sentWrites.js';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  hangUntilAborted,
  jsonResponse,
  type SentRequest,
  stubFetch,
  testFetcher,
} from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';

type Answer = (
  request: SentRequest,
  stop: () => void,
) => Response | Promise<Response>;

const COMMAND = {
  command: 'crm.customer.UpdateCustomer',
  aggregateId: 'cust-1',
  body: { name: 'Acme' },
};

function requestIdOf(request: SentRequest): string {
  return request.headers.get('Wow-Request-Id') ?? '';
}

function commandResult(
  requestId: string,
  overrides: Record<string, unknown> = {},
): Record<string, unknown> {
  return {
    format: 1,
    commandId: 'cmd-1',
    requestId,
    correlationId: 'cmd-1',
    ref: {
      type: { context: 'crm', name: 'customer' },
      tenantId: 't1',
      id: 'cust-1',
    },
    version: 2,
    status: 'succeeded',
    hop: { stage: 'committed' },
    function: {
      kind: 'command',
      context: 'crm',
      processor: 'customer',
      name: 'UpdateCustomer',
    },
    derived: [],
    signalTime: 1000,
    duplicate: false,
    results: {},
    ...overrides,
  };
}

function setupCommandHarness() {
  const sent: string[] = [];
  let answer: Answer = request =>
    jsonResponse(commandResult(requestIdOf(request)));
  let stop = () => {};

  stubFetch(request => {
    if (request.url.endsWith('/wow/manifest')) {
      return jsonResponse(TEST_MANIFEST as unknown as Manifest);
    }
    sent.push(requestIdOf(request));
    return answer(request, () => stop());
  });

  let clock = 1_000;
  const tools = createWowClientTools({
    services: {
      crm: {
        fetcher: testFetcher(),
        manifest: TEST_MANIFEST as unknown as Manifest,
      },
    },
    commandPolicy: {
      enabled: true,
      allowedCommands: ['crm.customer.UpdateCustomer'],
    },
    routePolicy: {
      enabled: true,
      allowWriteMethods: true,
      allowedRoutes: ['crm:syncWebhook'],
    },
    now: () => clock,
  });

  const commandTool = tools.find(tool => tool.name === 'wow_command_execute')!;
  const routeTool = tools.find(tool => tool.name === 'wow_service_route')!;

  const runTool = async (
    tool: typeof commandTool,
    args: ToolJsonObject,
    options: { answer?: Answer } = {},
  ): Promise<ToolJsonObject> => {
    const controller = new AbortController();
    stop = () => controller.abort();
    answer =
      options.answer ??
      (request => jsonResponse(commandResult(requestIdOf(request))));
    clock += 10;
    const callId = `call-${clock}`;
    await tool.confirmation!(args, { callId, signal: controller.signal });
    clock += 10;
    return (await tool.execute(args, {
      callId,
      signal: controller.signal,
      confirmedAt: clock,
    })) as ToolJsonObject;
  };

  return { sent, commandTool, routeTool, runTool };
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe('wow_command_execute accepted-wait outcome honesty', () => {
  it('reports accepted status, hop, chainEnded, pending, and warning on wait: "accepted" and keeps requestId for follow-up settlement', async () => {
    const harness = setupCommandHarness();

    const accepted = await harness.runTool(
      harness.commandTool,
      { ...COMMAND, wait: 'accepted' },
      {
        answer: request =>
          jsonResponse(
            commandResult(requestIdOf(request), {
              hop: { stage: 'accepted' },
              status: 'succeeded',
              version: null,
              chainEnded: true,
              pending: [{ stage: 'committed', context: 'crm' }],
            }),
            202,
          ),
      },
    );

    expect(accepted).toMatchObject({
      ok: true,
      mode: 'executed',
      status: 'accepted',
      hop: { stage: 'accepted' },
      chainEnded: true,
      pending: [{ stage: 'committed', context: 'crm' }],
      duplicate: false,
      requestId: harness.sent[0],
    });
    expect(accepted.status).not.toBe('succeeded');
    expect(accepted.warnings).toEqual(
      expect.arrayContaining([
        expect.stringContaining('only accepted for asynchronous processing'),
        expect.stringContaining('chainEnded: true'),
      ]),
    );

    // Follow-up wait: "committed" reuses the exact same requestId and settles it.
    const settled = await harness.runTool(
      harness.commandTool,
      { ...COMMAND, wait: 'committed' },
      {
        answer: request =>
          jsonResponse(
            commandResult(requestIdOf(request), {
              hop: { stage: 'committed' },
              status: 'succeeded',
              duplicate: true,
            }),
          ),
      },
    );

    expect(harness.sent[1]).toBe(harness.sent[0]);
    expect(settled).toMatchObject({
      ok: true,
      status: 'succeeded',
      hop: { stage: 'committed' },
      duplicate: true,
      requestId: harness.sent[0],
    });
    expect((settled.warnings as string[])[0]).toContain(
      'had been applied already',
    );

    // Once settled, a subsequent intentional call receives a fresh requestId.
    const next = await harness.runTool(harness.commandTool, COMMAND);
    expect(harness.sent[2]).not.toBe(harness.sent[0]);
    expect(next).toMatchObject({
      ok: true,
      status: 'succeeded',
      hop: { stage: 'committed' },
      requestId: harness.sent[2],
    });
  });

  it('reports succeeded and settles requestId when wait: "accepted" returns an already-committed duplicate', async () => {
    const harness = setupCommandHarness();

    const dup = await harness.runTool(
      harness.commandTool,
      { ...COMMAND, wait: 'accepted' },
      {
        answer: request =>
          jsonResponse(
            commandResult(requestIdOf(request), {
              hop: { stage: 'accepted' },
              status: 'succeeded',
              duplicate: true,
            }),
            200,
          ),
      },
    );

    expect(dup).toMatchObject({
      ok: true,
      status: 'succeeded',
      hop: { stage: 'accepted' },
      duplicate: true,
    });
    expect(dup.warnings).toEqual([
      expect.stringContaining('deduplicated as an already-committed request'),
    ]);

    // Settled duplicate should NOT retain the old requestId for the next call.
    await harness.runTool(harness.commandTool, COMMAND);
    expect(harness.sent[1]).not.toBe(harness.sent[0]);
  });
});

describe('aborted-command outcome message honesty', () => {
  it('says the command was stopped after sending rather than claiming the service answered it', async () => {
    const harness = setupCommandHarness();

    const aborted = await harness.runTool(harness.commandTool, COMMAND, {
      answer: (request, stop) => {
        queueMicrotask(stop);
        return hangUntilAborted(request);
      },
    });

    expect(aborted).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      retry: 'same-request',
      requestId: harness.sent[0],
    });
    expect(aborted.message).toBe(
      'The call was stopped after it was sent and before it was answered: whether it was applied is unknown.',
    );
    expect(aborted.message).not.toContain('The call was answered');
  });

  it('reports the same stopped message for a route aborted after sending and preserves server-side command-unknown messages when not aborted', async () => {
    const harness = setupCommandHarness();

    const abortedRoute = await harness.runTool(
      harness.routeTool,
      { context: 'crm', route: 'syncWebhook', body: { target: 'x' } },
      {
        answer: (request, stop) => {
          queueMicrotask(stop);
          return hangUntilAborted(request);
        },
      },
    );

    expect(abortedRoute).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      retry: 'same-request',
      message:
        'The call was stopped after it was sent and before it was answered: whether it was applied is unknown.',
    });

    const writes = new SentWrites();
    const serverUnknown = await writes.send({
      kind: 'command',
      identity: { cmd: 'UpdateCustomer' },
      signal: new AbortController().signal,
      command: 'crm.customer.UpdateCustomer',
      call: () =>
        Promise.reject(
          new WowProblemError({
            type: `urn:wow:error:${FrameworkErrorCodes.COMMAND_UNKNOWN}`,
            title: 'Command outcome unknown',
            status: 503,
            code: FrameworkErrorCodes.COMMAND_UNKNOWN,
            detail: 'Upstream broker timed out before confirming commit.',
          }),
        ),
    });

    expect(serverUnknown).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      retry: 'same-request',
    });
    expect(String(serverUnknown.message)).toContain(
      'Upstream broker timed out before confirming commit.',
    );

    // A late abort after a real service 503 wow.command.unknown preserves the server detail and retryAfterMs.
    const lateAbort = new AbortController();
    const lateServerUnknown = await writes.send({
      kind: 'command',
      identity: { cmd: 'UpdateCustomerLateAbort' },
      signal: lateAbort.signal,
      command: 'crm.customer.UpdateCustomer',
      call: () => {
        const problem = new WowProblemError(
          {
            type: `urn:wow:error:${FrameworkErrorCodes.COMMAND_UNKNOWN}`,
            title: 'Command outcome unknown',
            status: 503,
            code: FrameworkErrorCodes.COMMAND_UNKNOWN,
            detail: 'Service-side commit verification timed out.',
          },
          { retryAfterMs: 4_000, cause: new Error('HTTP 503') },
        );
        lateAbort.abort(new Error('caller cancelled late'));
        return Promise.reject(problem);
      },
    });
    expect(lateServerUnknown).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      retry: 'same-request',
      retryAfterMs: 4_000,
    });
    expect(String(lateServerUnknown.message)).toContain(
      'Service-side commit verification timed out.',
    );

    // A sanitized custom abort reason (losing signal.reason identity, with catalog retryAfterMs)
    // still reports the stopped-call message.
    const sanitizedAbort = new AbortController();
    const sanitizedReason = Object.assign(new Error('stop'), { request: {} });
    const abortedWithSanitizedReason = await writes.send({
      kind: 'command',
      identity: { cmd: 'UpdateCustomerSanitizedAbort' },
      signal: sanitizedAbort.signal,
      command: 'crm.customer.UpdateCustomer',
      call: () => {
        sanitizedAbort.abort(sanitizedReason);
        return Promise.reject(
          new WowProblemError(
            {
              type: `urn:wow:error:${FrameworkErrorCodes.COMMAND_UNKNOWN}`,
              title: 'Command outcome unknown',
              status: 503,
              code: FrameworkErrorCodes.COMMAND_UNKNOWN,
              detail:
                'The command was aborted by its caller after it was sent and before its whole answer was read: whether it committed is unknown.',
            },
            { cause: new Error('stop') },
          ),
        );
      },
    });
    expect(abortedWithSanitizedReason).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      retry: 'same-request',
      message:
        'The call was stopped after it was sent and before it was answered: whether it was applied is unknown.',
    });

    // A fetcher AbortError that carried a real HTTP 503 wow.command.unknown response
    // (preserving status on its sanitized cause and Retry-After) keeps the service answer
    // even if the caller aborts afterwards.
    const lateAbortAfterAbortNamedTransport = new AbortController();
    const transportAbortAnswer = await writes.send({
      kind: 'command',
      identity: { cmd: 'UpdateCustomerTransportAbortCause' },
      signal: lateAbortAfterAbortNamedTransport.signal,
      command: 'crm.customer.UpdateCustomer',
      call: () => {
        const cause = Object.assign(new Error('HTTP 503'), {
          name: 'AbortError',
          status: 503,
        });
        const problem = new WowProblemError(
          {
            type: `urn:wow:error:${FrameworkErrorCodes.COMMAND_UNKNOWN}`,
            title: 'Command outcome unknown',
            status: 503,
            code: FrameworkErrorCodes.COMMAND_UNKNOWN,
            detail: 'Gateway aborted upstream after forwarding command.',
          },
          { retryAfterMs: 6_000, cause },
        );
        lateAbortAfterAbortNamedTransport.abort(
          new Error('caller cancelled late'),
        );
        return Promise.reject(problem);
      },
    });
    expect(transportAbortAnswer).toMatchObject({
      ok: false,
      code: 'outcome_unknown',
      retry: 'same-request',
      retryAfterMs: 6_000,
    });
    expect(String(transportAbortAnswer.message)).toContain(
      'Gateway aborted upstream after forwarding command.',
    );
  });
});
