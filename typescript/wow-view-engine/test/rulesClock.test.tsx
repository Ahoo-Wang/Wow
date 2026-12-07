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

import { act, cleanup, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { useAskedAt, useRulesClock } from '../src/react/rulesClock.js';
import type { RecordRow } from '../src/record/index.js';
import type { RecordActions } from '../src/runtime/actions.js';
import type { RuntimeEnvironment } from '../src/runtime/environment.js';

const ROW: RecordRow = { key: 'o-1', data: {} };

function Harness({
  actions,
  rows,
  clock,
  opensAt,
}: {
  actions: RecordActions;
  rows: readonly RecordRow[];
  clock: Pick<RuntimeEnvironment, 'now'>;
  opensAt: number;
}) {
  const [now, setNow] = useAskedAt(clock);
  useRulesClock(actions, rows, [], now, clock, setNow);
  return (
    <output data-testid="state">
      {now.getTime() > opensAt ? 'open' : 'closed'}
    </output>
  );
}

function actionsOpeningAt(opensAt: number): RecordActions {
  return [
    {
      id: 'ship',
      label: 'Ship',
      available: (_row, { now }) =>
        now.getTime() > opensAt ? true : 'Not yet.',
      changesAt: (_row, { now }) =>
        now.getTime() > opensAt ? null : new Date(opensAt + 1),
      run: () => Promise.resolve(),
    },
  ];
}

describe('useRulesClock', () => {
  afterEach(() => {
    cleanup();
    vi.useRealTimers();
  });

  it('re-arms a follow-up timer when a timer fires slightly before changesAt (#8260)', () => {
    vi.useFakeTimers();
    const opensAt = 10_000;
    let clockMs = 8_500;
    const clock = { now: () => new Date(clockMs) };
    const actions = actionsOpeningAt(opensAt);

    render(
      <Harness
        actions={actions}
        rows={[ROW]}
        clock={clock}
        opensAt={opensAt}
      />,
    );
    expect(screen.getByTestId('state').textContent).toBe('closed');

    // Simulate a browser firing the 1_501ms timer 2ms early (clock still <= opensAt).
    clockMs = 9_999;
    act(() => {
      vi.advanceTimersByTime(1_501);
    });
    expect(screen.getByTestId('state').textContent).toBe('closed');

    // Once the follow-up timer fires after the recheck floor, the rule flips open.
    clockMs = 11_000;
    act(() => {
      vi.advanceTimersByTime(1_000);
    });
    expect(screen.getByTestId('state').textContent).toBe('open');
  });

  it('re-arms after the 24.8-day setTimeout cap when nextAt stays the same', () => {
    vi.useFakeTimers();
    const maxDelay = 2_147_483_647;
    const opensAt = maxDelay + 5_000;
    let clockMs = 0;
    const clock = { now: () => new Date(clockMs) };
    const actions = actionsOpeningAt(opensAt);

    render(
      <Harness
        actions={actions}
        rows={[ROW]}
        clock={clock}
        opensAt={opensAt}
      />,
    );
    expect(screen.getByTestId('state').textContent).toBe('closed');

    clockMs = maxDelay;
    act(() => {
      vi.advanceTimersByTime(maxDelay);
    });
    expect(screen.getByTestId('state').textContent).toBe('closed');

    clockMs = opensAt + 1;
    act(() => {
      vi.advanceTimersByTime(5_001);
    });
    expect(screen.getByTestId('state').textContent).toBe('open');
  });

  it('does not reset the active timer on unrelated re-renders with unchanged now and nextAt', () => {
    vi.useFakeTimers();
    const setTimeoutSpy = vi.spyOn(globalThis, 'setTimeout');
    const opensAt = 10_000;
    const clock = { now: () => new Date(5_000) };
    const actions = actionsOpeningAt(opensAt);

    const { rerender } = render(
      <Harness
        actions={actions}
        rows={[ROW]}
        clock={clock}
        opensAt={opensAt}
      />,
    );
    const armed = setTimeoutSpy.mock.calls.length;

    rerender(
      <Harness
        actions={actions}
        rows={[{ ...ROW }]}
        clock={clock}
        opensAt={opensAt}
      />,
    );
    expect(setTimeoutSpy.mock.calls.length).toBe(armed);
  });
});
