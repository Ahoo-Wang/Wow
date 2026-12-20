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
import { Project } from 'ts-morph';
import { applyTypeOnlyImports } from '../../src/finalize/typeOnlyImports';

/**
 * One project for the whole file: a new project parses TypeScript's library
 * before it can tell a type from a value, which with coverage on took most of
 * a test's time. Each call writes its own directory and removes it after.
 */
const project = new Project({ useInMemoryFileSystem: true });
let directories = 0;

function importsOf(...sources: string[]): string[][] {
  const directory = `/src-${++directories}`;
  const files = sources.map((source, index) =>
    project.createSourceFile(`${directory}/file${index}.ts`, source),
  );
  applyTypeOnlyImports(files);
  const imports = files.map(file =>
    file.getImportDeclarations().map(declaration => declaration.getText()),
  );
  files.forEach(file => project.removeSourceFile(file));
  return imports;
}

function importOf(source: string): string[] {
  return importsOf(source)[0];
}

describe('applyTypeOnlyImports', () => {
  it('emits import type when every specifier is used only as a type', () => {
    expect(
      importOf(`
        import { A, B, C, D } from './types';
        export interface X extends A { b: B[] }
        export type Y = Promise<C> | typeof D;
      `),
    ).toEqual(["import type { A, B, C, D } from './types';"]);
  });

  it('keeps a plain import when every specifier is used as a value', () => {
    expect(
      importOf(`
        import { api, Base, ContentTypeValues } from '@ahoo-wang/fetcher-decorator';
        @api()
        export class X extends Base {
          accept = ContentTypeValues.TEXT_EVENT_STREAM;
        }
      `),
    ).toEqual([
      "import { api, Base, ContentTypeValues } from '@ahoo-wang/fetcher-decorator';",
    ]);
  });

  it('marks type-only specifiers inline when values and types mix', () => {
    expect(
      importOf(`
        import { ApiMetadata, ApiMetadataCapable, api } from '@ahoo-wang/fetcher-decorator';
        @api()
        export class X implements ApiMetadataCapable {
          constructor(public readonly apiMetadata?: ApiMetadata) {}
        }
      `),
    ).toEqual([
      "import { type ApiMetadata, type ApiMetadataCapable, api } from '@ahoo-wang/fetcher-decorator';",
    ]);
  });

  it('treats the leftmost name of a qualified or property access as the reference', () => {
    expect(
      importOf(`
        import { Types, values } from './mod';
        export type T = Types.Nested.Name;
        export const v = values.nested.name;
      `),
    ).toEqual(["import { type Types, values } from './mod';"]);
  });

  it('removes a type modifier that a value use contradicts', () => {
    expect(
      importOf(`
        import type { A, B } from './mod';
        export const b = new B();
        export let a: A;
      `),
    ).toEqual(["import { type A, B } from './mod';"]);
    expect(
      importOf(`
        import { type A, type B } from './mod';
        export let a: A | B;
      `),
    ).toEqual(["import type { A, B } from './mod';"]);
  });

  it('ignores names that shadow an import', () => {
    expect(
      importOf(`
        import { path, Request } from './mod';
        export function load(path: string, request: Request) {
          return path + request;
        }
        export interface Options { path: Request }
      `),
    ).toEqual(["import type { path, Request } from './mod';"]);
  });

  it('follows the local name of an aliased specifier', () => {
    expect(
      importOf(`
        import { Order as _Order, create as make } from './types';
        export const order: _Order = make();
        export const alias = make;
      `),
    ).toEqual([
      "import { type Order as _Order, create as make } from './types';",
    ]);
    expect(
      importOf(`
        import { Order as _Order } from './types';
        export let order: _Order;
      `),
    ).toEqual(["import type { Order as _Order } from './types';"]);
  });

  it('leaves default and namespace imports as they are', () => {
    expect(
      importOf(`
        import Default, { A } from './mod';
        import * as ns from './ns';
        export let a: A | Default | ns.T;
      `),
    ).toEqual([
      "import Default, { A } from './mod';",
      "import * as ns from './ns';",
    ]);
  });

  it('plans every file before rewriting any of them', () => {
    expect(
      importsOf(
        `import { A } from './b';\nexport let a: A;`,
        `import { B } from './a';\nexport const b = B;`,
        `export const nothingImported = 1;`,
      ),
    ).toEqual([
      ["import type { A } from './b';"],
      ["import { B } from './a';"],
      [],
    ]);
  });

  it('is idempotent', () => {
    const file = project.createSourceFile(
      '/src/file.ts',
      `import { A, b } from './mod';\nexport const x: A = b;\n`,
    );
    applyTypeOnlyImports([file]);
    const once = file.getFullText();
    applyTypeOnlyImports([file]);
    expect(file.getFullText()).toBe(once);
    expect(once).toContain("import { type A, b } from './mod';");
  });

  it('prunes unused named imports and removes empty import declarations when pruneUnused is set', () => {
    const file = project.createSourceFile(
      `/src-${++directories}/pruned.ts`,
      `import { UnusedA, UnusedB } from './unused';\nimport { UsedType, UnusedC, usedVal } from './mixed';\n\nexport const v: UsedType = usedVal;\n`,
    );
    applyTypeOnlyImports([file], { pruneUnused: true, sort: true });
    expect(file.getFullText()).toBe(
      `import { type UsedType, usedVal } from './mixed';\n\nexport const v: UsedType = usedVal;\n`,
    );
    project.removeSourceFile(file);
  });

  it('sorts external modules before relative modules, specifiers in code-unit order, and barrel exports', () => {
    const file = project.createSourceFile(
      `/src-${++directories}/sorted.ts`,
      `import { b, A } from './local.js';\nimport { z, Alpha } from '@scope/pkg';\n\nexport const x: A = b(z, Alpha);\n`,
    );
    applyTypeOnlyImports([file], { pruneUnused: true, sort: true });
    expect(file.getFullText()).toBe(
      `import { Alpha, z } from '@scope/pkg';\nimport { type A, b } from './local.js';\n\nexport const x: A = b(z, Alpha);\n`,
    );
    project.removeSourceFile(file);

    const barrel = project.createSourceFile(
      `/src-${++directories}/index.ts`,
      `export * from './types.js';\nexport * from './basket/index.js';\nexport * from './client.js';\n`,
    );
    applyTypeOnlyImports([barrel], { pruneUnused: true, sort: true });
    expect(barrel.getFullText()).toBe(
      `export * from './basket/index.js';\nexport * from './client.js';\nexport * from './types.js';\n`,
    );
    project.removeSourceFile(barrel);
  });

  it('removes trailing blank lines when every import is pruned', () => {
    const file = project.createSourceFile(
      `/src-${++directories}/all-unused.ts`,
      `import { Unused } from './mod';\n\nexport const x = 1;\n`,
    );
    applyTypeOnlyImports([file], { pruneUnused: true, sort: true });
    expect(file.getFullText()).toBe(`export const x = 1;\n`);
    project.removeSourceFile(file);
  });

  it('prunes unused imports in place when pruneUnused is set without sorting', () => {
    const file = project.createSourceFile(
      `/src-${++directories}/in-place.ts`,
      `import { UnusedOnly } from './dead';\nimport { Unused, UsedType, usedVal } from './z';\nimport { Keep } from './a';\n\nexport const x: UsedType = usedVal;\nexport let y: Keep;\n`,
    );
    applyTypeOnlyImports([file], { pruneUnused: true });
    expect(
      file.getImportDeclarations().map(declaration => declaration.getText()),
    ).toEqual([
      "import { type UsedType, usedVal } from './z';",
      "import type { Keep } from './a';",
    ]);
    project.removeSourceFile(file);
  });

  it('breaks case-only module specifier and same-name alias ties deterministically when sorting', () => {
    const file = project.createSourceFile(
      `/src-${++directories}/ties.ts`,
      `import { Foo as b, Foo as A } from './mod.js';\nimport { Bar } from './Mod.js';\nimport { Baz } from './mod.js';\n\nexport type T = A | b | Bar | Baz;\n`,
    );
    applyTypeOnlyImports([file], { pruneUnused: true, sort: true });
    expect(
      file.getImportDeclarations().map(declaration => declaration.getText()),
    ).toEqual([
      "import type { Bar } from './Mod.js';",
      "import type { Foo as A, Foo as b } from './mod.js';",
      "import type { Baz } from './mod.js';",
    ]);
    project.removeSourceFile(file);
  });
});
