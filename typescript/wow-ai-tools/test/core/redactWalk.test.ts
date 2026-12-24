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
 * Unified edge-case table across all three callers of `walkRedacted`:
 * `redactValueTree` (`redactSensitiveValues`), `redactToolValue`, and
 * `redactObjectFields` (#10567). Each caller keeps its exact answers on:
 * 1. List positions in a path (`items.0.code` vs `items.code`)
 * 2. Empty secrets (`''`, `null`, `undefined`)
 * 3. Keys named `constructor` / `__proto__` / `prototype`
 * 4. Cycles (`[circular]` vs depth bound `[depth_limit]`)
 * 5. A leaf vs container at `MAX_REDACT_DEPTH`
 */

import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  MAX_REDACT_DEPTH,
  REDACTED_VALUE,
  redactSensitiveValues,
  redactToolValue,
} from '../../src/core/redact.js';
import {
  isSensitiveFieldName,
  redactObjectFields,
} from '../../src/view/redact.js';

function deepNest(wraps: number, inner: Record<string, unknown>) {
  let node: Record<string, unknown> = inner;
  for (let i = 0; i < wraps; i += 1) {
    node = { n: node };
  }
  return node;
}

describe('walkRedacted edge-case table across redactValueTree, redactToolValue, and redactObjectFields', () => {
  it('handles list positions in a path according to each caller policy', () => {
    const input = { items: [{ code: 'c-1', ok: 1 }] };

    // redactValueTree indexes list positions (`items.0.code` / `items.*.code`)
    expect(
      redactSensitiveValues(input, { sensitivePaths: ['items.0.code'] }),
    ).toEqual({
      items: [{ code: REDACTED_VALUE, ok: 1 }],
    });
    expect(
      redactSensitiveValues(input, { sensitivePaths: ['items.code'] }),
    ).toEqual(input);

    // redactToolValue keeps the array's path without an index (`items.code`)
    expect(
      redactToolValue(input as ToolJsonObject, new Set(['items.code'])),
    ).toEqual({
      items: [{ code: REDACTED_VALUE, ok: 1 }],
    });
    expect(
      redactToolValue(input as ToolJsonObject, new Set(['items.0.code'])),
    ).toEqual(input);

    // redactObjectFields keeps the array's path without an index (`items.code`)
    expect(redactObjectFields(input, path => path === 'items.code')).toEqual({
      items: [{ code: REDACTED_VALUE, ok: 1 }],
    });
    expect(redactObjectFields(input, path => path === 'items.0.code')).toEqual(
      input,
    );
  });

  it('handles empty secrets (empty string, null, undefined) per caller', () => {
    const input = { secret: '', nullSecret: null, ok: 'keep' };

    // redactValueTree: '' -> null, null -> null, undefined omitted
    expect(redactSensitiveValues({ ...input, gone: undefined })).toEqual({
      secret: null,
      nullSecret: null,
      ok: 'keep',
    });

    // redactToolValue: '' -> '[REDACTED]', null -> null
    expect(redactToolValue(input as ToolJsonObject)).toEqual({
      secret: REDACTED_VALUE,
      nullSecret: null,
      ok: 'keep',
    });

    // redactObjectFields: '' -> null, null -> null, undefined -> null
    expect(
      redactObjectFields({ ...input, gone: undefined }, isSensitiveFieldName),
    ).toEqual({
      secret: null,
      nullSecret: null,
      ok: 'keep',
      gone: null,
    });
  });

  it('strips constructor/__proto__/prototype in redactValueTree while keeping them as own keys in redactToolValue and redactObjectFields', () => {
    const payload = JSON.parse(
      '{"constructor":"own-ctor","__proto__":{"polluted":true},"prototype":"own-proto","safe":"ok"}',
    ) as Record<string, unknown>;

    expect(redactSensitiveValues(payload)).toEqual({ safe: 'ok' });

    const toolOut = redactToolValue(payload as ToolJsonObject) as Record<
      string,
      unknown
    >;
    expect(Object.prototype.hasOwnProperty.call(toolOut, 'constructor')).toBe(
      true,
    );
    expect(toolOut.constructor).toBe('own-ctor');
    expect(Object.prototype.hasOwnProperty.call(toolOut, '__proto__')).toBe(
      true,
    );
    expect(Object.prototype.hasOwnProperty.call(toolOut, 'prototype')).toBe(
      true,
    );

    const recordOut = redactObjectFields(
      payload,
      isSensitiveFieldName,
    ) as Record<string, unknown>;
    expect(Object.prototype.hasOwnProperty.call(recordOut, 'constructor')).toBe(
      true,
    );
    expect(recordOut.constructor).toBe('own-ctor');
    expect(Object.prototype.hasOwnProperty.call(recordOut, '__proto__')).toBe(
      true,
    );
    expect(Object.prototype.hasOwnProperty.call(recordOut, 'prototype')).toBe(
      true,
    );
  });

  it('handles circular references per caller', () => {
    const cyclic: Record<string, unknown> = { ok: 1 };
    cyclic.self = cyclic;

    expect(redactSensitiveValues(cyclic)).toEqual({
      ok: 1,
      self: '[circular]',
    });
    expect(redactToolValue(cyclic as never)).toEqual({
      ok: 1,
      self: '[circular]',
    });

    // redactObjectFields bounds cycles by depth without returning [circular]
    const recordOut = JSON.stringify(
      redactObjectFields(cyclic, isSensitiveFieldName),
    );
    expect(recordOut).toContain('[depth_limit]');
    expect(recordOut).not.toContain('[circular]');
  });

  it('handles a leaf vs nested container at MAX_REDACT_DEPTH per caller', () => {
    // 24 wraps -> inner object sits at depth 24, its property sits at depth 25 (> MAX_REDACT_DEPTH)
    const leafAtBound = deepNest(MAX_REDACT_DEPTH, { leaf: 'kept' });
    const containerAtBound = deepNest(MAX_REDACT_DEPTH, {
      nested: { inner: 1 },
    });

    // redactValueTree & redactToolValue cut even a leaf at depth 25
    expect(JSON.stringify(redactSensitiveValues(leafAtBound))).toContain(
      '"leaf":"[depth_limit]"',
    );
    expect(JSON.stringify(redactToolValue(leafAtBound as never))).toContain(
      '"leaf":"[depth_limit]"',
    );

    // redactObjectFields keeps a leaf at depth 25 and stops only at a container
    expect(
      JSON.stringify(redactObjectFields(leafAtBound, isSensitiveFieldName)),
    ).toContain('"leaf":"kept"');
    expect(
      JSON.stringify(
        redactObjectFields(containerAtBound, isSensitiveFieldName),
      ),
    ).toContain('"nested":"[depth_limit]"');
  });
});
