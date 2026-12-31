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

import { expect } from 'vitest';
import { page } from 'vitest/browser';
// The global a story hands its pictures to is declared there.
import type {} from '../stories/view-engine/screenshot.js';

const SETTLE_TIMEOUT_MS = 3_000;

const NO_TRANSITIONS_MARK = 'data-visual-no-transitions';

/**
 * No CSS transition starts in this project. Under reduced motion the
 * stylesheets shorten a transition to 0.01ms and do not remove it, so a
 * checkbox a story toggles still started one on its `background-color`.
 * Chromium may then paint that background through its compositor, and a
 * rounded corner came out one pixel different in some runs. Only here:
 * readers and the interaction stories keep the stylesheets as they are.
 */
function disableTransitions(): void {
  if (document.head.querySelector(`style[${NO_TRANSITIONS_MARK}]`)) return;
  const style = document.createElement('style');
  style.setAttribute(NO_TRANSITIONS_MARK, '');
  style.textContent =
    '*, *::before, *::after { transition-property: none !important; }';
  document.head.append(style);
}

disableTransitions();

function nextAnimationFrame(): Promise<void> {
  return new Promise(resolve => requestAnimationFrame(() => resolve()));
}

function layoutSignature(element: Element): string {
  const parts: string[] = [];
  const record = (target: Element) => {
    const box = target.getBoundingClientRect();
    parts.push(`${box.left},${box.top},${box.width},${box.height}`);
  };
  record(element);
  for (const plot of element.querySelectorAll('[data-slot="chart-plot"]')) {
    record(plot);
    const svg = plot.querySelector(':scope > div > div > svg');
    if (svg) record(svg);
  }
  return parts.join('|');
}

function chartsReady(element: Element): boolean {
  for (const frame of element.querySelectorAll('[data-slot="chart"]')) {
    if (!frame.hasAttribute('data-drawn')) return false;
  }
  return true;
}

/**
 * Waits for fonts, initial chart draws (`data-drawn`), and two consecutive
 * animation frames with unchanged element, plot, and chart SVG bounding boxes
 * so deferred ResizeObserver deliveries and ECharts resizes settle before
 * capturing a screenshot. Bounded as a whole by `SETTLE_TIMEOUT_MS` so an
 * unstable page still reaches `toMatchScreenshot`. CSS transitions are not
 * waited for: one that exists fails the picture (`assertNoTransitions`).
 */
async function settleForScreenshot(element: Element): Promise<void> {
  const deadline = performance.now() + SETTLE_TIMEOUT_MS;
  if (document.fonts?.ready) {
    let timer: ReturnType<typeof setTimeout> | undefined;
    await Promise.race([
      document.fonts.ready,
      new Promise<void>(resolve => {
        timer = setTimeout(resolve, Math.max(0, deadline - performance.now()));
      }),
    ]).finally(() => {
      if (timer !== undefined) clearTimeout(timer);
    });
  }
  let previous: string | undefined;
  let stableFrames = 0;
  while (performance.now() < deadline) {
    await nextAnimationFrame();
    if (!chartsReady(element)) {
      previous = undefined;
      stableFrames = 0;
      continue;
    }
    const current = layoutSignature(element);
    if (current === previous) {
      stableFrames += 1;
      if (stableFrames >= 2) return;
    } else {
      previous = current;
      stableFrames = 0;
    }
  }
}

/**
 * Fails before a picture is taken of a page that may still be moving: the
 * charts animate unless the reader asked for less motion. The project
 * declares it (`vitest.config.ts`) and `vitest.setup.ts` applies it; this
 * says so when either stops, or a story undoes it.
 */
function assertReducedMotion(name: string): void {
  if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) return;
  throw new Error(
    `Screenshot "${name}" needs reduced motion, but ` +
      '`(prefers-reduced-motion: reduce)` does not match: it could be taken ' +
      "mid-animation. The project's `reducedMotion` (vitest.config.ts) is " +
      'applied as each file begins (.storybook/vitest.setup.ts).',
  );
}

/**
 * Fails before a picture is taken while a CSS transition exists in it, in
 * whatever state: `disableTransitions` leaves none, so one that is there
 * comes from a story or a stylesheet that turned them on again, and its
 * picture could differ from run to run.
 */
function assertNoTransitions(element: Element, name: string): void {
  const found = element
    .getAnimations({ subtree: true })
    .filter(animation => animation instanceof CSSTransition)
    .map(transition => {
      const effect = transition.effect as KeyframeEffect | null;
      const target = effect?.target;
      const slot = target?.getAttribute('data-slot');
      return (
        `${transition.transitionProperty} (${transition.playState}) on ` +
        (target?.localName ?? 'no element') +
        (slot ? `[data-slot="${slot}"]` : '') +
        (effect?.pseudoElement ?? '')
      );
    });
  if (found.length === 0) return;
  throw new Error(
    `Screenshot "${name}" needs a page without CSS transitions, but found ` +
      `${found.length}: ${found.join(', ')}. The \`visual\` project turns ` +
      'them off (.storybook/vitest.visual.ts); a story or a stylesheet ' +
      'turned these on again with `transition-property: … !important`.',
  );
}

function describeBox(target: Element | null | undefined): string {
  if (!target) return 'missing';
  const { left, top, width, height } = target.getBoundingClientRect();
  return `left=${left} top=${top} width=${width} height=${height}`;
}

/**
 * How every sparkline is drawn, logged beside a failed comparison: the
 * pictures alone do not say whether a line's box moved or its path did. As
 * text, since a report folds objects.
 */
function logSparklines(element: Element, name: string): void {
  try {
    const lines: string[] = [];
    const frames = element.querySelectorAll('[data-chart="sparkline"]');
    frames.forEach((frame, index) => {
      // `data-drawn` is the frame's; the label and the SVG are its plot's.
      const plot = frame.querySelector('[data-slot="chart-plot"]');
      const svg = plot?.querySelector(':scope > div > div > svg');
      lines.push(
        `#${index} drawn=${frame.hasAttribute('data-drawn')} ` +
          `label=${plot?.getAttribute('aria-label') ?? 'none'}`,
        `  plot ${describeBox(plot)}`,
        `  svg ${describeBox(svg)}`,
      );
      for (const path of svg?.querySelectorAll('path') ?? []) {
        const within = path.closest('defs, clipPath')?.localName;
        lines.push(
          `  path ${within ? `in ${within}` : 'painted'} ` +
            `d=${path.getAttribute('d') ?? 'none'}`,
        );
      }
    });
    if (lines.length === 0) return;
    console.error(
      [`Sparklines of failed screenshot "${name}":`, ...lines].join('\n'),
    );
  } catch {
    // Never in place of the comparison's own error.
  }
}

/**
 * The `visual` project's one addition to the interaction setup: a story's
 * `matchScreenshot` compares for real (themes.md 5.5). The comparison, the
 * paths and the tolerance are the project's (`vitest.config.ts`); a missing
 * or different picture fails the story, and `-u` writes the new one.
 */
globalThis.storybookScreenshot = async (element, name) => {
  assertReducedMotion(name);
  await settleForScreenshot(element);
  assertNoTransitions(element, name);
  // A locator, not the element: `expect.element` compares a locator once,
  // but an element it polls — a different picture was taken, compared and
  // written again every 50 ms until the story's 15 s ran out (vitest
  // 4.1.11 marks the matcher "assert once" only on the locator path), so a
  // mismatch read as a timeout. With the locator it fails on its first
  // comparison, its reference, actual and diff written next to the
  // baseline (`.vitest-attachments`). The 6 s is the matcher's own wait for
  // a page that holds still: one that never does says so, with its
  // pictures, rather than timing the whole story out.
  try {
    await expect
      .element(page.elementLocator(element))
      .toMatchScreenshot(name, { timeout: 6_000 });
  } catch (error) {
    logSparklines(element, name);
    throw error;
  }
};
