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
 * #9068: every member of a stored board fed a value of each wrong type, read
 * as a board opens and as it takes the store's state whole. The golden says
 * what the reader gets: the board refused in the engine's words, or as it
 * opens. Never a TypeError, never anything that escapes.
 */

import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  BOARD_BASE,
  BOARD_MEMBERS,
  BOARD_PATHS,
  WRONG,
  lines,
  readStoredBoard,
  withMember,
} from './fixtures/storedShapes.js';

describe('a stored board not of a board\u2019s shape (#9068)', () => {
  it(
    'is read on every path without a TypeError',
    { timeout: 120_000 },
    async () => {
      const rows: [string, string][] = [];
      const configs: [string, unknown][] = [
        ['as it should be', BOARD_BASE],
        ...BOARD_MEMBERS.flatMap(path =>
          Object.entries(WRONG).map(([type, value]): [string, unknown] => [
            `${path.join('.')} a ${type}`,
            withMember(BOARD_BASE, path, value),
          ]),
        ),
      ];
      for (const [label, config] of configs)
        for (const path of BOARD_PATHS)
          rows.push([
            `${label} @ ${path}`,
            await readStoredBoard(path, config),
          ]);

      expect(
        rows.filter(([, outcome]) =>
          /TypeError|unhandled|logged|dashboard\.panel\.failed/.test(outcome),
        ),
      ).toEqual([]);
      await expect(lines(rows)).toMatchFileSnapshot(
        join(import.meta.dirname, 'snapshots', 'storedShapes-board.txt'),
      );
    },
  );
});
