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
 * The public surface, name by name (A-16, D29).
 *
 * Every layer index re-exported its files, and the root entry re-exported the
 * layers, so a helper written for `/react` or `/ui` became a promise to every
 * host the moment its file had an `export` — the runtime's scheduler, its
 * store and its listener sets among them. Once the package is published each
 * such name is a compatibility burden, and nothing said which ones were meant.
 *
 * So each entry's exports are kept as a list under `test/surface/`, one name
 * a line with whether it is a type or a value, and this suite compares the
 * source entries with it. A change to the list is a change to the public
 * surface: it shows up in review as one, and it is made on purpose with
 * `pnpm exec vitest run test/publicSurface.test.ts -u`. `scripts/verify-package.mjs`
 * holds each built JavaScript entry to the same list's values.
 */

import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';
import { COMMANDS } from '../theme-check/cli';
import {
  ENTRIES,
  PACKAGE_ROOT,
  entryExports,
  exportsOf,
  type Entry,
  type ExportKind,
} from './fixtures/exports.js';

/** Where each entry's list lives, beside this suite. */
const LISTS: Record<Entry, string> = {
  '@ahoo-wang/wow-view-engine': 'surface/root.txt',
  '@ahoo-wang/wow-view-engine/react': 'surface/react.txt',
  '@ahoo-wang/wow-view-engine/react/surface-host':
    'surface/react-surface-host.txt',
  '@ahoo-wang/wow-view-engine/spi': 'surface/spi.txt',
  '@ahoo-wang/wow-view-engine/ui': 'surface/ui.txt',
  '@ahoo-wang/wow-view-engine/ui/embed': 'surface/ui-embed.txt',
  '@ahoo-wang/wow-view-engine/ui/workbench': 'surface/ui-workbench.txt',
  '@ahoo-wang/wow-view-engine/ui/dashboard': 'surface/ui-dashboard.txt',
  '@ahoo-wang/wow-view-engine/testing': 'surface/testing.txt',
  '@ahoo-wang/wow-view-engine/react-router': 'surface/react-router.txt',
};

/**
 * Primary entries whose values never overlap; `/ui/embed`, `/ui/workbench` and
 * `/ui/dashboard` are curated slices of `/ui`, and `/react/surface-host` one of
 * `/react`, sharing the exact same runtime bindings
 * (`scripts/verify-package.mjs` enforces `Object.is` identity).
 */
const PRIMARY_ENTRIES: readonly Entry[] = [
  '@ahoo-wang/wow-view-engine',
  '@ahoo-wang/wow-view-engine/react',
  '@ahoo-wang/wow-view-engine/spi',
  '@ahoo-wang/wow-view-engine/ui',
  '@ahoo-wang/wow-view-engine/testing',
  '@ahoo-wang/wow-view-engine/react-router',
];

const UI_SUB_ENTRIES: readonly Entry[] = [
  '@ahoo-wang/wow-view-engine/ui/embed',
  '@ahoo-wang/wow-view-engine/ui/workbench',
  '@ahoo-wang/wow-view-engine/ui/dashboard',
];

const REACT_SUB_ENTRIES: readonly Entry[] = [
  '@ahoo-wang/wow-view-engine/react/surface-host',
];

/** One entry's list as the file holds it: a heading, then `kind name`. */
function list(entry: Entry, names: ReadonlyMap<string, ExportKind>): string {
  const lines = [...names]
    .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
    .map(([name, kind]) => `${kind.padEnd(5)} ${name}`);
  return [
    `# ${entry} — from ${ENTRIES[entry]}.`,
    '# Written by test/publicSurface.test.ts; a change here is a change to',
    '# the public surface (README「Entries」, docs/design/decisions.md D29).',
    ...lines,
    '',
  ].join('\n');
}

describe('the public surface of each entry', () => {
  for (const entry of Object.keys(ENTRIES) as Entry[])
    it(`${entry} exports exactly its list`, async () => {
      await expect(list(entry, entryExports(entry))).toMatchFileSnapshot(
        LISTS[entry],
      );
    });

  /**
   * Workspace tooling (`typescript/storybook/.storybook/sourceAliases.ts`)
   * resolves every code export `./x` of `package.json` directly to `src/x.ts`
   * or `src/x/index.ts`. Holding every declared code entry to a real source
   * file at that path — exporting the exact same bindings as the built entry —
   * keeps Storybook's source aliases from breaking or drifting (#11538).
   */
  it('resolves every code export subpath to a matching source file', () => {
    const manifest = JSON.parse(
      readFileSync(join(PACKAGE_ROOT, 'package.json'), 'utf8'),
    ) as {
      name: string;
      exports: Record<string, string | { import?: string }>;
    };
    const codeSubpaths = Object.entries(manifest.exports)
      .filter(
        ([subpath, target]) =>
          subpath !== './package.json' &&
          !subpath.includes('*') &&
          typeof target === 'object' &&
          typeof target.import === 'string',
      )
      .map(([subpath]) => subpath);

    expect(codeSubpaths.length).toBeGreaterThan(0);

    for (const subpath of codeSubpaths) {
      const candidates =
        subpath === '.'
          ? [join(PACKAGE_ROOT, 'src', 'index.ts')]
          : [
              join(PACKAGE_ROOT, 'src', `${subpath.slice(2)}.ts`),
              join(PACKAGE_ROOT, 'src', subpath.slice(2), 'index.ts'),
            ];
      const sourceFile = candidates.find(existsSync);
      expect(
        sourceFile,
        `${subpath} must have a source file at ${candidates.join(' or ')}`,
      ).toBeDefined();

      const entry = (
        subpath === '.' ? manifest.name : `${manifest.name}${subpath.slice(1)}`
      ) as Entry;
      expect(entry in ENTRIES).toBe(true);
      expect(
        [...exportsOf(sourceFile!)].sort(([a], [b]) => a.localeCompare(b)),
      ).toEqual(
        [...entryExports(entry)].sort(([a], [b]) => a.localeCompare(b)),
      );
    }
  });

  /**
   * The root's values are what a host holds: the engine and its stores,
   * one kernel entry per kind and stage, the definitions' helpers, the
   * errors and their guards. Every name past them was once a value nothing
   * outside the package imported, so the count is pinned: a new one is a
   * decision this test asks for, not an export a file wrote for a
   * neighbour. Raise it in the same change that names the value in the
   * root's list and says why a host needs it.
   */
  it('keeps the root entry to the values a host holds', () => {
    const values = [...entryExports('@ahoo-wang/wow-view-engine')].filter(
      ([, kind]) => kind === 'value',
    );
    // 54: `isActionInputError`, the guard of the one error a host builds
    // and throws into the engine, read by its shape as every other (#7073);
    // `isReferenceLabelTimeoutError` beside the error `onError` reports
    // (D486 ⑥, rule 3). Six values only the package and its stories read
    // left the root then: `CHART_TYPES`, `DEFAULT_MISSING_KEY`,
    // `fitChartSlots`, `isAnalysisRuntime`, `isDateTimeFilterValue`,
    // `resolveDateTimeRange`, `TEMPORAL_FIELD_KIND_IDS`.
    // 58 (#9056): +3 sources: `localSource`, `scopedSource`, `snapshotSource`.
    // 70 (D623/D624): +12 dataset & tiered store host values:
    // `synthesizeDefaultDatasetViews`, `ephemeralViewStore`, `localViewStore`,
    // `datasetReferenceActions`, `sameEntityReference`,
    // `crossDatasetDrillConditions`, `listDatasetsCached`,
    // `resolveDatasetEntry`, `invalidateDatasetDirectoryCache`,
    // `viewPermissionsFromCapabilities`, `probeRemoteViewStoreCapabilities`,
    // `permissionsForRolePreset`.
    // 71 (#9723): +1 `enumOptionsFromDescriptor`, opt-in descriptor enum label
    // shortening and FieldTone overlay helper for host view definitions.
    // 70 (#9770): `datasetReferenceActions` left with the dataset row actions.
    // 69 (#10458): `localSource` left: it answered some queries otherwise than
    // a Wow service.
    // 68 (#10471): `permissionsForRolePreset` left: `ViewHost.rolePreset`
    // applies the bound internally and hosts do not need the helper.
    // 67 (#10564): `ephemeralViewStore` left: `new MemoryViewStore(...)` is
    // the same in-memory store.
    // 68 (GT-VE-03): +1 `isBlankFilter`: a host's own field kind whose value
    // is a filter tree answers `isBlank` with it, as `elementMatch` does.
    expect(values).toHaveLength(68);
  });

  /**
   * A value lives in one primary entry only, and every value in the `/ui/*`
   * sub-entries (`/ui/embed`, `/ui/workbench`, `/ui/dashboard`) is a strict
   * subset of `/ui` (so `/ui` stays 100% backward-compatible and `verify-package`
   * holds every shared export to `Object.is` identity across built chunks).
   * `/react/surface-host` is held to `/react` the same way.
   */
  it('exports each value from one entry only', () => {
    const homes = new Map<string, Entry[]>();
    for (const entry of PRIMARY_ENTRIES)
      for (const [name, kind] of entryExports(entry))
        if (kind === 'value')
          homes.set(name, [...(homes.get(name) ?? []), entry]);
    expect([...homes].filter(([, entries]) => entries.length > 1)).toEqual([]);

    const uiExports = entryExports('@ahoo-wang/wow-view-engine/ui');
    for (const sub of UI_SUB_ENTRIES) {
      const missing = [...entryExports(sub)]
        .filter(([name, kind]) => uiExports.get(name) !== kind)
        .map(([name, kind]) => `${sub}: ${kind} ${name}`);
      expect(missing).toEqual([]);
    }

    const reactExports = entryExports('@ahoo-wang/wow-view-engine/react');
    for (const sub of REACT_SUB_ENTRIES) {
      const missing = [...entryExports(sub)]
        .filter(([name, kind]) => reactExports.get(name) !== kind)
        .map(([name, kind]) => `${sub}: ${kind} ${name}`);
      expect(missing).toEqual([]);
    }
  });

  /**
   * The runtime's parts stay behind the entry: what a host holds is the
   * engine and the contracts, and these are what the engine is built from.
   * Named here as well as in the list, so that putting one back is a
   * decision this suite asks for twice.
   */
  it('keeps the runtime’s parts off the root entry', () => {
    const root = entryExports('@ahoo-wang/wow-view-engine');
    const parts = [
      'RuntimeStore',
      'RequestRunner',
      'listenerSet',
      'RefreshTimer',
      'DataViewRuntime',
      'RecordDataViewRuntime',
      'DashboardViewRuntime',
      'dataViewRuntime',
      'ViewRuntimeOptions',
      'ManagedViewRuntime',
      'DashboardRuntimeOptions',
      'WriteLedger',
      'ViewChanges',
      'ValueCandidateSources',
    ].filter(name => root.has(name));
    expect(parts).toEqual([]);
  });
});

/**
 * The package's command is surface too (theme-architecture.md 5.2, S7): the
 * `bin` a host's CI calls, and each subcommand it answers. Kept as a list
 * beside the entries', made on purpose with `-u`.
 */
describe('the types the public signatures name', () => {
  /**
   * A signature names the engine's own types, React's and the Wow client's,
   * never a library the engine happens to draw with: a host should not have
   * to install a component kit, an icon set or a chart library to write the
   * types of what it holds, and the engine stays free to swap one. Read off
   * API Extractor's reports, whose imports are every outside name a
   * signature uses.
   */
  const PEERS = /^(?:react|@ahoo-wang\/[\w-]+)(?:\/[\w./-]+)?$/;

  it('imports nothing but React and the Wow client into any entry', () => {
    const vendors = Object.values(LISTS).flatMap(list => {
      const report = list
        .replace('surface/', 'api/')
        .replace('.txt', '.api.md');
      const source = readFileSync(join(import.meta.dirname, report), 'utf8');
      return [...source.matchAll(/^import .* from '([^']+)';$/gm)]
        .map(([, from]) => from)
        .filter(from => !PEERS.test(from))
        .map(from => `${report}: ${from}`);
    });
    expect(vendors).toEqual([]);
  });
});

describe('the public surface of the command', () => {
  it('names exactly its list', async () => {
    const manifest = JSON.parse(
      readFileSync(join(import.meta.dirname, '../package.json'), 'utf8'),
    ) as { bin?: Record<string, string> };
    const lines = Object.entries(manifest.bin ?? {}).flatMap(
      ([command, file]) => [
        `bin   ${command} → ${file}`,
        ...COMMANDS.map(subcommand => `cmd   ${command} ${subcommand}`),
      ],
    );
    await expect(
      [
        "# The package's command — its bin and subcommands.",
        '# Written by test/publicSurface.test.ts; a change here is a change to',
        '# the public surface (the theming guide「Checking a theme」, docs/design/ui/theme.md).',
        ...lines,
        '',
      ].join('\n'),
    ).toMatchFileSnapshot('surface/bin.txt');
  });
});
