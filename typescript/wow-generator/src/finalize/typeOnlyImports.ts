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

import type {
  ImportDeclaration,
  ImportSpecifier,
  SourceFile,
  ts,
} from 'ts-morph';
import { Node, SyntaxKind } from 'ts-morph';

/**
 * Whether an identifier sits in a position TypeScript erases: a type
 * annotation, a type argument, an `implements` clause, an interface's
 * `extends` clause or a `typeof` type query. A class's `extends` clause, a
 * decorator, an initializer or an `export { … }` is a value position.
 *
 * This is the classification `@typescript-eslint/consistent-type-imports`
 * applies, so the generated imports satisfy that rule.
 */
function isTypePosition(identifier: Node): boolean {
  let child: Node = identifier;
  for (
    let parent = child.getParent();
    parent;
    child = parent, parent = parent.getParent()
  ) {
    // `Namespace.Type` and `namespace.value`: the reference is the leftmost name.
    if (Node.isQualifiedName(parent)) {
      if (parent.getLeft() !== child) return false;
      continue;
    }
    if (Node.isPropertyAccessExpression(parent)) {
      if (parent.getExpression() !== child) return false;
      continue;
    }
    if (Node.isExpressionWithTypeArguments(parent)) {
      const clause = parent.getParent();
      const owner = clause?.getParent();
      return !(
        Node.isHeritageClause(clause) &&
        clause.getToken() === SyntaxKind.ExtendsKeyword &&
        (Node.isClassDeclaration(owner) || Node.isClassExpression(owner))
      );
    }
    return Node.isTypeNode(parent);
  }
  return false;
}

/** Options for {@link applyTypeOnlyImports}. */
export interface TypeOnlyImportOptions {
  /** Remove named import specifiers never referenced in the file (default: false). */
  readonly pruneUnused?: boolean;
  /**
   * Sort import declarations and named specifiers deterministically (external
   * before relative, code-unit order for named specifiers) and sort barrel
   * re-exports by module specifier (default: false).
   */
  readonly sort?: boolean;
}

/** Case-insensitive code-unit comparison for module specifiers. */
function compareCaseInsensitive(a: string, b: string): number {
  const al = a.toLowerCase();
  const bl = b.toLowerCase();
  if (al !== bl) return al < bl ? -1 : 1;
  if (a !== b) return a < b ? -1 : 1;
  return 0;
}

/** Code-unit comparison matching TypeScript's case-sensitive specifier order. */
function compareCodeUnits(a: string, b: string): number {
  if (a === b) return 0;
  return a < b ? -1 : 1;
}

/** External packages before relative paths, sorted case-insensitively. */
function compareModuleSpecifiers(a: string, b: string): number {
  const aRelative = a.startsWith('.');
  const bRelative = b.startsWith('.');
  if (aRelative !== bRelative) return aRelative ? 1 : -1;
  return compareCaseInsensitive(a, b);
}

interface PlannedSpecifier {
  readonly name: string;
  readonly alias?: string;
  readonly typeOnly: boolean;
}

interface PlannedImport {
  readonly moduleSpecifier: string;
  readonly specifiers: readonly PlannedSpecifier[];
  readonly allTypeOnly: boolean;
}

function formatPlannedImport(planned: PlannedImport): string {
  const names = planned.specifiers
    .map(spec => {
      const prefix = !planned.allTypeOnly && spec.typeOnly ? 'type ' : '';
      return spec.alias
        ? `${prefix}${spec.name} as ${spec.alias}`
        : `${prefix}${spec.name}`;
    })
    .join(', ');
  const keyword = planned.allTypeOnly ? 'import type' : 'import';
  return `${keyword} { ${names} } from '${planned.moduleSpecifier}';`;
}

/**
 * Plans the type-only form (and optional unused pruning / deterministic sort)
 * of every named import in a source file. Planning reads the type checker;
 * applying only edits text, so every file can be planned against one program
 * before any file changes.
 */
function planTypeOnlyImports(
  sourceFile: SourceFile,
  pruneUnused: boolean,
  sort: boolean,
): (() => void)[] {
  const plans: (() => void)[] = [];
  const allImports = sourceFile.getImportDeclarations();
  const declarations = allImports.filter(
    declaration =>
      !declaration.getDefaultImport() &&
      !declaration.getNamespaceImport() &&
      declaration.getNamedImports().length > 0,
  );

  if (declarations.length > 0) {
    const localNames = new Set(
      declarations.flatMap(declaration =>
        declaration
          .getNamedImports()
          .map(specifier =>
            (specifier.getAliasNode() ?? specifier.getNameNode()).getText(),
          ),
      ),
    );
    const referencedSymbols = new Set<ts.Symbol>();
    const valueSymbols = new Set<ts.Symbol>();
    sourceFile.forEachDescendant((node, traversal) => {
      if (Node.isImportDeclaration(node)) {
        traversal.skip();
        return;
      }
      if (Node.isIdentifier(node) && localNames.has(node.getText())) {
        // The checker resolves shadowing: a parameter named like an import is
        // a different symbol from the import's alias.
        const symbol = node.getSymbol();
        if (symbol) {
          referencedSymbols.add(symbol.compilerSymbol);
          if (!isTypePosition(node)) valueSymbols.add(symbol.compilerSymbol);
        }
      }
    });

    const isReferenced = (specifier: ImportSpecifier): boolean => {
      const symbol = specifier.getSymbol();
      return !symbol || referencedSymbols.has(symbol.compilerSymbol);
    };
    const isTypeOnly = (specifier: ImportSpecifier): boolean => {
      const symbol = specifier.getSymbol();
      // Without a symbol the use cannot be proven type-only; keep it a value.
      return !!symbol && !valueSymbols.has(symbol.compilerSymbol);
    };

    if (sort && declarations.length === allImports.length) {
      const firstStart = declarations[0].getStart();
      const lastEnd = declarations[declarations.length - 1].getEnd();
      const planned: PlannedImport[] = [];
      for (const declaration of declarations) {
        const specifiers = declaration
          .getNamedImports()
          .filter(specifier => !pruneUnused || isReferenced(specifier))
          .map((specifier): PlannedSpecifier => ({
            name: specifier.getName(),
            alias: specifier.getAliasNode()?.getText(),
            typeOnly: isTypeOnly(specifier),
          }))
          .sort((a, b) => {
            const byName = compareCodeUnits(a.name, b.name);
            return byName !== 0
              ? byName
              : compareCodeUnits(a.alias ?? '', b.alias ?? '');
          });
        if (specifiers.length === 0) continue;
        planned.push({
          moduleSpecifier: declaration.getModuleSpecifierValue(),
          specifiers,
          allTypeOnly: specifiers.every(spec => spec.typeOnly),
        });
      }
      planned.sort((a, b) =>
        compareModuleSpecifiers(a.moduleSpecifier, b.moduleSpecifier),
      );
      plans.push(() => {
        const text = sourceFile.getFullText();
        if (planned.length === 0) {
          let end = lastEnd;
          while (
            end < text.length &&
            (text[end] === '\n' || text[end] === '\r')
          ) {
            end++;
          }
          sourceFile.replaceWithText(
            text.slice(0, firstStart) + text.slice(end),
          );
          return;
        }
        const replacement = planned.map(formatPlannedImport).join('\n');
        sourceFile.replaceWithText(
          text.slice(0, firstStart) + replacement + text.slice(lastEnd),
        );
      });
    } else {
      for (const declaration of declarations) {
        plans.push(
          planDeclaration(declaration, pruneUnused, isReferenced, isTypeOnly),
        );
      }
    }
  }

  if (sort) {
    const exports = sourceFile
      .getExportDeclarations()
      .filter(declaration => declaration.hasModuleSpecifier());
    if (exports.length > 1) {
      const firstStart = exports[0].getStart();
      const lastEnd = exports[exports.length - 1].getEnd();
      const items = exports.map(declaration => ({
        specifier: declaration.getModuleSpecifierValue()!,
        text: declaration.getText(),
      }));
      const sorted = [...items].sort((a, b) =>
        compareModuleSpecifiers(a.specifier, b.specifier),
      );
      if (sorted.some((item, index) => item.text !== items[index].text)) {
        const replacement = sorted.map(item => item.text).join('\n');
        plans.push(() => {
          const text = sourceFile.getFullText();
          sourceFile.replaceWithText(
            text.slice(0, firstStart) + replacement + text.slice(lastEnd),
          );
        });
      }
    }
  }

  return plans;
}

function planDeclaration(
  declaration: ImportDeclaration,
  pruneUnused: boolean,
  isReferenced: (specifier: ImportSpecifier) => boolean,
  isTypeOnly: (specifier: ImportSpecifier) => boolean,
): () => void {
  const specifiers = declaration.getNamedImports();
  const kept = pruneUnused
    ? specifiers.map(isReferenced)
    : specifiers.map(() => true);
  const remaining = specifiers.filter((_, index) => kept[index]);
  if (remaining.length === 0) {
    return () => declaration.remove();
  }
  const typeOnly = remaining.map(isTypeOnly);
  const allTypeOnly = typeOnly.every(Boolean);
  return () => {
    specifiers.forEach((specifier, index) => {
      if (!kept[index]) specifier.remove();
    });
    remaining.forEach((specifier, index) => {
      const inline = !allTypeOnly && typeOnly[index];
      if (specifier.isTypeOnly() !== inline) specifier.setIsTypeOnly(inline);
    });
    if (declaration.isTypeOnly() !== allTypeOnly) {
      declaration.setIsTypeOnly(allTypeOnly);
    }
  };
}

/**
 * Rewrites named imports by how each file uses them, as
 * `@typescript-eslint/consistent-type-imports` expects:
 *
 * - every specifier used only as a type: `import type { A, B } from '…'`;
 * - values and types mixed: `import { type A, b } from '…'`;
 * - values only: `import { a, b } from '…'`.
 *
 * Usage alone decides, so an existing `type` modifier that a value use
 * contradicts is removed. Default and namespace imports are left as they are.
 */
export function applyTypeOnlyImports(
  sourceFiles: readonly SourceFile[],
  options: TypeOnlyImportOptions = {},
): void {
  const pruneUnused = options.pruneUnused ?? false;
  const sort = options.sort ?? false;
  const plans = sourceFiles.flatMap(file =>
    planTypeOnlyImports(file, pruneUnused, sort),
  );
  for (const apply of plans) apply();
}
