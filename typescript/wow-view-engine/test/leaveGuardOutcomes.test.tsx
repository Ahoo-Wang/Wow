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
import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { WriteState } from '../src/index.js';
import { useLeaveGuard } from '../src/react/index.js';
import { issue } from '../src/filter/index.js';
import { mine } from './fixtures.js';

afterEach(cleanup);

const payload = {
  action: 'rename',
  id: 'orders-1',
  revision: '1',
  title: 'Renamed',
} as const;

const outcomes: Record<WriteState['kind'], WriteState> = {
  conflict: { kind: 'conflict', requestId: 'r', payload, remote: mine },
  rejected: {
    kind: 'rejected',
    requestId: 'r',
    payload,
    issue: issue('view.write.forbidden', []),
  },
  unknown: { kind: 'unknown', requestId: 'r', payload },
};

function guard(write: WriteState | null, dirty = false) {
  const onLeave = vi.fn();
  const next = vi.fn();
  const { result } = renderHook(() =>
    useLeaveGuard({ dirty, write }, { onLeave, guardUnload: false }),
  );
  act(() => result.current.request(next));
  return { result, onLeave, next };
}

describe('leaving a view that holds an outcome (#8104)', () => {
  // Each row: the outcome, whether the draft is dirty, whether the guard
  // asks (as on main), and whether leaving without asking settles it.
  it.each([
    ['conflict', false, false, true],
    ['rejected', false, false, true],
    ['unknown', false, true, false],
    ['conflict', true, true, false],
    ['rejected', true, true, false],
  ] as const)(
    '%s (dirty: %s) asks %s and settles on leaving unasked %s',
    (kind, dirty, asks, settlesUnasked) => {
      const { result, onLeave, next } = guard(outcomes[kind], dirty);
      expect(result.current.asking).toBe(asks);
      expect(onLeave).toHaveBeenCalledTimes(settlesUnasked ? 1 : 0);
      expect(next).toHaveBeenCalledTimes(asks ? 0 : 1);
    },
  );

  it.each(['conflict', 'rejected', 'unknown'] as const)(
    'stays with a %s held when the reader stays, and settles it once they leave',
    kind => {
      const { result, onLeave, next } = guard(outcomes[kind], true);
      act(() => result.current.cancel());
      expect(onLeave).not.toHaveBeenCalled();
      expect(next).not.toHaveBeenCalled();

      act(() => result.current.request(next));
      act(() => result.current.confirm());
      expect(onLeave).toHaveBeenCalledTimes(1);
      expect(next).toHaveBeenCalledTimes(1);
    },
  );

  it('leaves a view with no outcome and a clean draft without settling anything', () => {
    const { onLeave, next } = guard(null);
    expect(onLeave).not.toHaveBeenCalled();
    expect(next).toHaveBeenCalledTimes(1);
  });
});
