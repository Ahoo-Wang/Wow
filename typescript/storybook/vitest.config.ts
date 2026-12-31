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

import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { storybookTest } from '@storybook/addon-vitest/vitest-plugin';
import { playwright } from '@vitest/browser-playwright';
import { defineConfig } from 'vitest/config';
import { emulateMedia } from './.storybook/media.js';
import { pageListeners } from './.storybook/pageListeners.js';
import { realMouse, realMouseAway } from './.storybook/realMouse.js';
import { sourceAliases } from './.storybook/sourceAliases.js';
import { DurationShardSequencer } from './scripts/shard-sequencer.mjs';

const currentDirectory = path.dirname(fileURLToPath(import.meta.url));

// Local runs use Chromium; CI sets the full acceptance matrix. Vitest reports
// every instance, so a failure in one browser does not hide the others.
const browsers = (process.env.STORYBOOK_BROWSERS ?? 'chromium')
  .split(',')
  .map(name => name.trim())
  .filter(Boolean);

// A browser in Playwright's Linux container rather than one on this machine
// (scripts/linux-browser.mjs): the one way to reproduce what CI's Linux
// browsers do — fonts, ICU, compositing — from a Mac, and the only browser
// the screenshot baselines are taken in. The container reaches the Vitest
// server on this machine's loopback through Playwright's own proxy.
const remoteBrowser = process.env.STORYBOOK_BROWSER_WS
  ? {
      wsEndpoint: process.env.STORYBOOK_BROWSER_WS,
      exposeNetwork: '<loopback>',
    }
  : undefined;

// The per-test limit. Unset, Vitest's browser default (15s) holds: pull
// requests (ci.yml) and local runs keep it. Only the
// nightly Firefox and WebKit legs (typescript-storybook-browsers.yml) set
// it longer, because their runners are slow — measured 3–15× slower than a
// Mac on the same stories (2026-10-01: 1.2s locally, 19s there) — not to
// let a failure through: a story that is wrong still fails there, on its
// assertion.
const testTimeout = Number(process.env.STORYBOOK_TEST_TIMEOUT) || undefined;

export default defineConfig({
  optimizeDeps: {
    include: ['dayjs', 'react/compiler-runtime'],
  },
  test: {
    // `--shard` splits the files by their measured duration
    // (test-durations.json) rather than by a hash of their paths.
    sequence: { sequencer: DurationShardSequencer },
    projects: [
      // Plain unit tests of the story data (the retail generator and the fake
      // data source `rowSource`): Node, no browser, no Storybook. Wow's
      // packages resolve to their sources, as in Storybook, so this runs
      // without a package build.
      {
        extends: true,
        resolve: {
          // The retail views are opened by a headless engine
          // (`retail/views.test.ts`): no React, no DOM. The stories' data
          // source (`rowSource`) is the engine's own in-memory source.
          alias: sourceAliases(path.join(currentDirectory, '..'), [
            'wow-client',
            'wow-view-engine',
            'wow-view-store',
          ]),
        },
        test: {
          name: 'unit',
          environment: 'node',
          include: ['stories/**/*.test.ts'],
        },
      },
      storybookProject('storybook', {
        tags: ['test'],
        instances: browsers.map(browser => ({ browser })),
        reducedMotion: 'no-preference',
      }),
      // The screenshot baselines (themes.md 5.5): the stories tagged
      // `visual`, compared picture by picture. Only against the Linux
      // container (`pnpm test:visual`), so no machine compares its own fonts
      // with the baselines; elsewhere the project does not exist.
      ...(remoteBrowser
        ? [
            storybookProject('visual', {
              tags: ['visual'],
              instances: [{ browser: 'chromium' as const }],
              setupFiles: [
                path.join(currentDirectory, '.storybook/vitest.visual.ts'),
              ],
              // One width for every picture, the desktop a board is built
              // for; and no motion, so a picture is never mid-transition.
              viewport: { width: 1280, height: 900 },
              reducedMotion: 'reduce',
              contextOptions: { deviceScaleFactor: 1 },
            }),
          ]
        : []),
    ],
  },
});

/**
 * The stories as browser tests: the interaction project, and the visual one
 * that runs the `visual` stories again with their pictures compared.
 */
function storybookProject(
  name: string,
  options: {
    tags: string[];
    instances: { browser: 'chromium' | 'firefox' | 'webkit' }[];
    /**
     * The motion the project's pages are asked for. Said here and nowhere
     * else: `.storybook/vitest.setup.ts` reads it and emulates it as each
     * file begins, which would override one in `contextOptions`.
     */
    reducedMotion: 'reduce' | 'no-preference';
    setupFiles?: string[];
    viewport?: { width: number; height: number };
    contextOptions?: { deviceScaleFactor: number };
  },
) {
  return {
    extends: true,
    plugins: [
      storybookTest({
        configDir: path.join(currentDirectory, '.storybook'),
        tags: { include: options.tags },
      }),
    ],
    test: {
      name,
      ...(testTimeout ? { testTimeout } : {}),
      provide: { reducedMotion: options.reducedMotion },
      setupFiles: [
        path.join(currentDirectory, '.storybook/vitest.setup.ts'),
        ...(options.setupFiles ?? []),
      ],
      browser: {
        enabled: true,
        // The browser's own mouse, for what a built event cannot stand in
        // for (.storybook/realMouse.ts), the media the page is laid out for
        // (.storybook/media.ts), and the listeners a file may have left on
        // the page (.storybook/pageListeners.ts).
        commands: { realMouse, realMouseAway, emulateMedia, pageListeners },
        fileParallelism: false,
        headless: true,
        provider: playwright({
          launchOptions: {
            channel: process.env.STORYBOOK_BROWSER_CHANNEL || undefined,
          },
          connectOptions: remoteBrowser,
          contextOptions: options.contextOptions,
        }),
        instances: options.instances,
        ...(options.viewport ? { viewport: options.viewport } : {}),
        expect: {
          toMatchScreenshot: {
            comparatorName: 'pixelmatch' as const,
            // The container draws the same page to the same pixel every
            // time; a baseline that moves at all is a change to look at.
            comparatorOptions: { allowedMismatchedPixelRatio: 0 },
            // `baselines/<story file>/<name>-<browser>.png`: no platform in
            // the name — the browser is always the container's — and not
            // `__screenshots__`, where a failing test drops its own picture.
            resolveScreenshotPath: ({
              root,
              testFileName,
              arg,
              browserName,
              ext,
            }: {
              root: string;
              testFileName: string;
              arg: string;
              browserName: string;
              ext: string;
            }) =>
              path.join(
                root,
                'baselines',
                testFileName,
                `${arg}-${browserName}${ext}`,
              ),
          },
        },
      },
    },
  };
}
