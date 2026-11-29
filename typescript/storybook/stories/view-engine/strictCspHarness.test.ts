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

import { describe, expect, it } from 'vitest';
import { isHarnessSource } from './strictCspHarness.js';

/**
 * The files whose violations the strict-CSP stories leave to the harness
 * (#7312): Storybook's own csf overlay as each browser reports it, and
 * nothing else that could carry an inline style past the policy.
 */

const DEPS =
  'http://localhost:63315/node_modules/.cache/storybook/10.6.8/7e1049fcd6afe6751ed904edd93bab352a2b8198f4d9bd48673ca1a63f61dc35/sb-vitest/deps';

describe('the harness sources of the strict-CSP stories', () => {
  it("takes Storybook's csf overlay with or without Vite's version query", () => {
    // Chromium reports the file as it is; Firefox and WebKit, as the
    // nightly of 2026-11-28 did, with the `?v=` it was imported with.
    expect(isHarnessSource(`${DEPS}/csf-Be0G1S0F.js`)).toBe(true);
    expect(isHarnessSource(`${DEPS}/csf-Be0G1S0F.js?v=0e677179`)).toBe(true);
    expect(
      isHarnessSource(
        'http://localhost:63315/node_modules/@storybook/addon-a11y/dist/preview.js?v=0e677179',
      ),
    ).toBe(true);
  });

  it('refuses every other source, the engine and its libraries first', () => {
    for (const file of [
      // An inline style of the page itself names no file.
      '',
      // The engine, and a library bundled into the deps beside the overlay.
      'http://localhost:63315/@fs/repo/typescript/wow-view-engine/src/ui/record/RecordTable.tsx?t=1764360000000',
      `${DEPS}/@ahoo-wang_wow-view-engine_ui.js?v=0e677179`,
      `${DEPS}/csf-Be0G1S0F.js.map`,
      // A query that is not Vite's version, or something after it.
      `${DEPS}/csf-Be0G1S0F.js?v=0e677179&import=/src/engine.js`,
      `${DEPS}/csf-Be0G1S0F.js?url=/src/engine.js`,
      `${DEPS}/csf-Be0G1S0F.js?v=0e677179/../engine.js`,
    ])
      expect(isHarnessSource(file), file).toBe(false);
  });
});
