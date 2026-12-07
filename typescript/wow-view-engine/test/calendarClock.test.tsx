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
 * Reactive calendar boundaries under the React Compiler (#8206):
 *
 * - An embedded board's freshness label (`EmbedFreshness` / `useReadingDay`)
 *   adds the day when midnight passes — automatically via its one-shot timer
 *   and on any re-render after a clock jump — and holds zero timers once the
 *   day has turned or when `readAt` is null.
 * - A table datetime cell (`ViewSurface` / `tableTime` / `useCalendarYear`)
 *   adds the year when the calendar year turns — on re-render with a stable
 *   `clock` reference, on `visibilitychange`, and at New Year's midnight —
 *   without attaching timers to `ViewSurfaceProps.clock` or looping under
 *   `vi.runAllTimers()`.
 */

import { act, cleanup, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  MemoryViewStore,
  ViewEngine,
  type ViewInstance,
} from '../src/index.js';
import {
  EmbeddedDashboard,
  ViewSurface,
  cellValue,
  useSurfaceDisplay,
  useViewMessages,
  zhCN,
  type DisplayField,
} from '../src/ui/index.js';
import { useCalendarYear, useReadingDay } from '../src/ui/kit/calendarClock.js';
import { msUntilNext, readingTime } from '../src/ui/kit/displayTime.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  resourcesOf,
  testEnvironment,
  testSource,
} from './fixtures.js';

afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

const SHANGHAI = 'Asia/Shanghai';
const AT_2026 = Date.parse('2026-09-17T13:19:08Z');
const DATETIME: DisplayField = { kind: 'datetime' };

function boardEngine(
  environment: ReturnType<typeof testEnvironment>['environment'],
) {
  const saved: ViewInstance = {
    id: 'v-1',
    definitionId: 'orders',
    title: 'By region',
    scope: 'shared',
    revision: '1',
    config: analysisConfig({ layout: 'table' }),
  };
  const board: ViewInstance = {
    id: 'b-1',
    definitionId: 'overview',
    title: 'Operations',
    scope: 'shared',
    revision: '1',
    config: dashboardConfig({
      panels: [
        {
          id: 'p-1',
          kind: 'view',
          title: 'By region',
          instanceId: 'v-1',
          bindings: [],
          layout: { x: 0, y: 0, w: 12, h: 4 },
        },
      ],
    }),
  };
  return new ViewEngine({
    resources: resourcesOf([ordersDefinition(), overviewDefinition()], () =>
      testSource(),
    ),
    store: new MemoryViewStore({ instances: [saved, board] }),
    environment,
  });
}

describe('EmbeddedDashboard freshness label across midnight (#8206)', () => {
  it('auto-updates at midnight without a parent re-render and disarms its timer', async () => {
    const clock = testEnvironment(new Date('2026-09-16T10:30:00Z'));
    const engine = boardEngine(clock.environment);
    render(
      <EmbeddedDashboard
        engine={engine}
        instanceId="b-1"
        withRefresh
        autoRefresh={false}
      />,
    );
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="embed-read-at"]')?.textContent,
      ).toMatch(/^Updated .*10:30/),
    );
    expect(clock.timers).toBe(1);

    act(() => {
      clock.advance(24 * 60 * 60_000);
    });
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="embed-read-at"]')?.textContent,
      ).toMatch(/Sep 16, 2026.*10:30|2026.*10:30/),
    );
    expect(clock.timers).toBe(0);
  });

  it('updates on parent re-render even when a custom clock jumped without firing timers', async () => {
    let now = new Date('2026-09-16T10:30:00Z');
    const base = testEnvironment(now);
    const engine = boardEngine({
      ...base.environment,
      now: () => now,
    });
    const { rerender } = render(
      <EmbeddedDashboard
        engine={engine}
        instanceId="b-1"
        withRefresh
        autoRefresh={false}
      />,
    );
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="embed-read-at"]')?.textContent,
      ).toMatch(/^Updated .*10:30/),
    );

    now = new Date('2026-09-17T10:30:00Z');
    rerender(
      <EmbeddedDashboard
        engine={engine}
        instanceId="b-1"
        withRefresh
        withTitle
        autoRefresh={false}
      />,
    );
    await waitFor(() =>
      expect(
        document.querySelector('[data-slot="embed-read-at"]')?.textContent,
      ).toMatch(/Sep 16, 2026.*10:30|2026.*10:30/),
    );
  });
});

describe('useReadingDay timer lifecycle', () => {
  function DayProbe({
    readAt,
    env,
  }: {
    readAt: number | null;
    env: Pick<
      ReturnType<typeof testEnvironment>['environment'],
      'now' | 'setTimeout' | 'clearTimeout'
    >;
  }) {
    return <span data-testid="day">{useReadingDay(readAt, env, 'UTC')}</span>;
  }

  it('arms no timer when readAt is null or already on a past day, and clears on unmount', () => {
    const clock = testEnvironment(new Date('2026-09-17T10:00:00Z'));
    const { rerender, unmount } = render(
      <DayProbe readAt={null} env={clock.environment} />,
    );
    expect(clock.timers).toBe(0);

    rerender(
      <DayProbe
        readAt={Date.parse('2026-09-16T10:00:00Z')}
        env={clock.environment}
      />,
    );
    expect(clock.timers).toBe(0);

    rerender(
      <DayProbe
        readAt={Date.parse('2026-09-17T10:00:00Z')}
        env={clock.environment}
      />,
    );
    expect(clock.timers).toBe(1);
    unmount();
    expect(clock.timers).toBe(0);
  });

  it('re-arms on early wakeup and stops without looping on a pinned clock under vi.runAllTimers()', () => {
    // Early wakeup: first callback fires while clock moved forward but is still Sep 16.
    let now = new Date('2026-09-16T23:58:00Z');
    const callbacks: (() => void)[] = [];
    const env = {
      now: () => now,
      setTimeout: (cb: () => void) => {
        callbacks.push(cb);
        return callbacks.length;
      },
      clearTimeout: () => {},
    };
    render(<DayProbe readAt={now.getTime()} env={env} />);
    expect(callbacks).toHaveLength(1);

    now = new Date('2026-09-16T23:59:00Z');
    act(() => callbacks[0]());
    expect(callbacks).toHaveLength(2);
    expect(screen.getByTestId('day').textContent).toBe('2026-09-16');

    now = new Date('2026-09-17T00:00:01Z');
    act(() => callbacks[1]());
    expect(screen.getByTestId('day').textContent).toBe('2026-09-17');
    expect(callbacks).toHaveLength(2);
    cleanup();

    // Pinned `now()` with fake `globalThis.setTimeout`: terminates cleanly.
    vi.useFakeTimers({ now: new Date('2026-09-16T23:59:55Z') });
    const pinned = new Date('2026-09-16T23:59:55Z');
    render(
      <DayProbe
        readAt={pinned.getTime()}
        env={{
          now: () => pinned,
          setTimeout: (cb, ms) => globalThis.setTimeout(cb, ms),
          clearTimeout: id =>
            globalThis.clearTimeout(id as ReturnType<typeof setTimeout>),
        }}
      />,
    );
    act(() => {
      vi.runAllTimers();
    });
    expect(screen.getByTestId('day').textContent).toBe('2026-09-16');
  });
});

describe('ViewSurface tableTime across year boundary (#8206)', () => {
  function TimeCell({ value, extra }: { value: number; extra?: string }) {
    const messages = useViewMessages();
    const display = useSurfaceDisplay();
    return (
      <div data-testid="cell" data-extra={extra}>
        {cellValue(value, DATETIME, messages, display, 'table')}
      </div>
    );
  }

  it('adds the year on re-render when a stable clock crosses New Year, with zero runtime timers', () => {
    const clock = testEnvironment(new Date('2026-10-01T00:00:00Z'));
    const { rerender } = render(
      <ViewSurface
        messages={zhCN}
        locale="zh-CN"
        timeZone={SHANGHAI}
        clock={clock.environment}
      >
        <TimeCell value={AT_2026} extra="a" />
      </ViewSurface>,
    );
    expect(screen.getByTestId('cell').textContent).toBe('09-17 21:19');
    expect(clock.timers).toBe(0);

    clock.advance(95 * 24 * 60 * 60_000);
    rerender(
      <ViewSurface
        messages={zhCN}
        locale="zh-CN"
        timeZone={SHANGHAI}
        clock={clock.environment}
      >
        <TimeCell value={AT_2026} extra="b" />
      </ViewSurface>,
    );
    expect(screen.getByTestId('cell').textContent).toBe('2026-09-17 21:19');
    expect(clock.timers).toBe(0);
  });

  it('auto-updates at New Year midnight without re-render and terminates under vi.runAllTimers()', () => {
    // 23:59:55 on 2026-12-31 in Asia/Shanghai.
    vi.useFakeTimers({ now: new Date('2026-12-31T15:59:55Z') });
    render(
      <ViewSurface messages={zhCN} locale="zh-CN" timeZone={SHANGHAI}>
        <TimeCell value={AT_2026} />
      </ViewSurface>,
    );
    expect(screen.getByTestId('cell').textContent).toBe('09-17 21:19');

    act(() => {
      vi.advanceTimersByTime(6_000);
    });
    expect(screen.getByTestId('cell').textContent).toBe('2026-09-17 21:19');
    // Must not loop after rolling into 2027.
    act(() => {
      vi.runAllTimers();
    });
    expect(screen.getByTestId('cell').textContent).toBe('2026-09-17 21:19');
  });

  it('updates on visibilitychange across New Year and stops without looping on a pinned Dec 31 clock', () => {
    let now = new Date('2026-06-01T00:00:00Z');
    const clock = { now: () => now };
    render(
      <ViewSurface
        messages={zhCN}
        locale="zh-CN"
        timeZone={SHANGHAI}
        clock={clock}
      >
        <TimeCell value={AT_2026} />
      </ViewSurface>,
    );
    expect(screen.getByTestId('cell').textContent).toBe('09-17 21:19');

    now = new Date('2027-01-02T00:00:00Z');
    act(() => {
      document.dispatchEvent(new Event('visibilitychange'));
    });
    expect(screen.getByTestId('cell').textContent).toBe('2026-09-17 21:19');
    cleanup();

    // Pinned clock on Dec 31 + early wakeup: re-arms when advancing, stops when pinned.
    vi.useFakeTimers({ now: new Date('2026-12-31T23:59:50Z') });
    let step = new Date('2026-12-31T23:59:50Z');
    let ticks = 0;
    const stepping = {
      now: () => {
        if (ticks === 1) step = new Date('2026-12-31T23:59:55Z');
        return step;
      },
    };
    const origSetTimeout = globalThis.setTimeout;
    const spy = vi
      .spyOn(globalThis, 'setTimeout')
      .mockImplementation((cb, ms) => {
        return origSetTimeout(() => {
          ticks += 1;
          (cb as () => void)();
        }, ms);
      });
    function YearProbe() {
      return <span data-testid="year">{useCalendarYear(stepping, 'UTC')}</span>;
    }
    render(<YearProbe />);
    act(() => {
      vi.runAllTimers();
    });
    expect(screen.getByTestId('year').textContent).toBe('2026');
    spy.mockRestore();
  });
});

describe('msUntilNext and readingTime helpers', () => {
  it('computes positive delays for valid, omitted, and invalid time zones and accepts Date or ISO day', () => {
    const now = new Date('2026-09-16T10:35:00Z');
    expect(msUntilNext('day', now, 'UTC')).toBe(
      Date.parse('2026-09-17T00:00:00Z') - now.getTime(),
    );
    expect(msUntilNext('year', now, 'UTC')).toBe(
      Date.parse('2027-01-01T00:00:00Z') - now.getTime(),
    );
    expect(msUntilNext('day', now, undefined)).toBeGreaterThan(0);
    expect(msUntilNext('day', now, 'Not/A_Zone')).toBeGreaterThan(0);
    expect(
      readingTime(now, new Date('2026-09-16T23:00:00Z'), {
        locale: 'en-US',
        timeZone: 'UTC',
      }),
    ).toMatch(/^10:35/);
    expect(
      readingTime(now, '2026-09-17', { locale: 'en-US', timeZone: 'UTC' }),
    ).toMatch(/Sep 16, 2026.*10:35/);
  });
});
