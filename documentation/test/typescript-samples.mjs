import {cpSync, existsSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync} from 'node:fs'
import {createRequire} from 'node:module'
import {dirname, join, relative} from 'node:path'
import {fileURLToPath, pathToFileURL} from 'node:url'
import ts from 'typescript'

// The TypeScript samples of the TypeScript pages, the package READMEs and the
// view engine's Skills,
// checked against the built packages so that a sample that drifts from the API
// fails CI instead of its reader. Build the packages first:
// `pnpm --filter documentation^... build`.
//
// Every ```ts / ```tsx block is one of two kinds:
//
// - An example: it has an import or a statement that runs. It is compiled
//   strictly as its own module, in a directory per page, exactly as a reader
//   would paste it.
// - A signature: only declarations without bodies, as the reference pages
//   print them. It is compiled as a declaration file, importing every name it
//   uses but does not declare from the packages; a name no package exports is
//   an error, and so is a declared name its package does not export.
//
// HTML comments, invisible on the site and on npm, steer the block after them:
//
//   <!-- typecheck: skip — why -->      not TypeScript on its own (a JSX fragment, a before/after)
//   <!-- typecheck: file=cart.ts -->    the module's name, so later blocks import './cart'
//   <!-- typecheck-context
//   declare const snapshots: SnapshotQueryClient<unknown>
//   -->                                 prepended to the block: what the prose around it defined
//
// A ```json block with `file=` is written too. A page that shows the reader a
// `tsconfig.json` this way is a project page: its examples compile as the
// project the page walks through, not in the shared program below. They are
// written to `src/` beside that tsconfig.json, with a package.json of
// `"type": "module"` (what such a page asks for), and compiled with exactly
// the page's compiler options; the packages its imports name, and the
// `@types/*` its `types` names (or, for a subpath such as `vite/client`, the
// package that ships it), must appear in a `pnpm add` of the page. So a page
// whose instructions do not work as written fails here. A `file=` may name a
// subdirectory (`src/descriptor.json`) to put a data file beside the sources.
//
// Anywhere in a page:
//
//   <!-- typecheck-generated: examples/eshop/web/src/generated/basket -->
//       copy committed generator output into the page's directory as ./generated
//   <!-- typecheck-generate: openapi.json -->
//       run wow-generator on the page's block named openapi.json into ./generated

const repository = fileURLToPath(new URL('../../', import.meta.url))
const documentation = join(repository, 'documentation')
// Inside documentation/node_modules, so that the samples resolve the packages
// the documentation package depends on.
const work = join(documentation, 'node_modules/.cache/typescript-samples')

const markdown = (dir) =>
    existsSync(dir)
        ? readdirSync(dir, {recursive: true})
              .map((file) => file.split('\\').join('/'))
              // A Skill's eval cases are prompts and graders, not samples.
              .filter((file) => file.endsWith('.md') && !/(?:^|\/)evals\//.test(file))
              .map((file) => join(dir, file))
        : []

export const SOURCES = [
    ...['en', 'zh'].flatMap((locale) => [
        ...markdown(join(documentation, `docs/${locale}/typescript`)),
        ...markdown(join(documentation, `docs/${locale}/data`)),
        ...markdown(join(documentation, `docs/${locale}/reference/typescript`)),
    ]),
    ...['wow-client', 'wow-generator', 'wow-react', 'wow-view-engine', 'wow-view-store', 'wow-ai-tools'].flatMap((pkg) =>
        ['README.md', 'README.zh-CN.md'].map((readme) => join(repository, 'typescript', pkg, readme)),
    ),
    // The view engine's Skills teach by example; their samples compile too.
    ...['wow-view-definition', 'wow-view-host'].flatMap((skill) => markdown(join(repository, 'skills', skill))),
].sort()

/** Entry points a signature may take names from, by package. */
const ENTRIES = {
    'wow-client': ['@ahoo-wang/wow-client', '@ahoo-wang/wow-client/dsl'],
    'wow-react': ['@ahoo-wang/wow-react'],
    'wow-generator': ['@ahoo-wang/wow-generator'],
    'wow-view-engine': [
        '@ahoo-wang/wow-view-engine',
        '@ahoo-wang/wow-view-engine/react',
        '@ahoo-wang/wow-view-engine/ui',
        '@ahoo-wang/wow-view-engine/testing',
        '@ahoo-wang/wow-view-engine/react-router',
    ],
    'wow-view-store': ['@ahoo-wang/wow-view-store'],
    'wow-ai-tools': [
        '@ahoo-wang/wow-ai-tools',
        '@ahoo-wang/wow-ai-tools/client',
        '@ahoo-wang/wow-ai-tools/registry',
        '@ahoo-wang/wow-ai-tools/view',
    ],
    fetcher: [
        '@ahoo-wang/fetcher',
        '@ahoo-wang/fetcher-decorator',
        '@ahoo-wang/fetcher-eventstream',
        '@ahoo-wang/fetcher-openapi',
        '@ahoo-wang/cosec-fetcher',
    ],
}

/** The package a page documents, whose entries come first. */
function packageOf(page) {
    if (/^skills\/wow-view-/.test(page)) return 'wow-view-engine'
    // The view engine's guides (`typescript/view-engine/*`) document that package.
    if (/(?:^|\/)typescript\/view-engine\/[a-z-]+\.md$/.test(page)) return 'wow-view-engine'
    if (/(?:^|\/)typescript\/ai-tools\.md$/.test(page)) return 'wow-ai-tools'
    const match = /(?:reference\/typescript\/|^typescript\/)(wow-[a-z-]+)/.exec(page)
    return match && ENTRIES[match[1]] ? match[1] : 'wow-client'
}

const FENCE = /^( *)(`{3,}|~{3,})\s*([\w-]*)(.*)$/
const TYPESCRIPT = new Set(['ts', 'tsx', 'typescript'])

/** The fenced blocks of a page, with the directives written just before each. */
export function blocks(text) {
    const lines = text.split('\n')
    const found = []
    for (let index = 0; index < lines.length; index++) {
        const open = FENCE.exec(lines[index])
        if (!open) continue
        const [, indent, fence, language] = open
        let end = index + 1
        while (end < lines.length && !lines[end].trimStart().startsWith(fence)) end++
        const code = lines
            .slice(index + 1, end)
            .map((line) => (line.startsWith(indent) ? line.slice(indent.length) : line.trimStart()))
            .join('\n')
        found.push({line: index + 1, language, code, ...directives(lines, index)})
        index = end
    }
    return found
}

/** The HTML comments written between the previous paragraph and a fence. */
function directives(lines, fence) {
    const comments = []
    let at = fence - 1
    while (at >= 0 && lines[at].trim() === '') at--
    while (at >= 0 && lines[at].trim().endsWith('-->')) {
        let start = at
        while (start >= 0 && !lines[start].includes('<!--')) start--
        if (start < 0) break
        comments.unshift(lines.slice(start, at + 1).join('\n'))
        at = start - 1
        while (at >= 0 && lines[at].trim() === '') at--
    }
    const result = {skip: undefined, file: undefined, context: ''}
    for (const comment of comments) {
        const body = comment.trim().replace(/^<!--/, '').replace(/-->$/, '')
        const head = /^\s*typecheck(-context)?\s*:?\s*/.exec(body)
        if (!head) continue
        const rest = body.slice(head[0].length)
        if (head[1]) result.context += `${rest.trim()}\n`
        else if (/^skip\b/.test(rest)) result.skip = rest.replace(/^skip[\s:—–-]*/, '').trim()
        else if (/^file=/.test(rest)) result.file = rest.replace(/^file=/, '').trim()
    }
    return result
}

/** Page-wide directives. */
function pageDirectives(text) {
    return {
        generated: [...text.matchAll(/<!--\s*typecheck-generated:\s*(\S+)\s*-->/g)].map(([, path]) => path),
        generate: [...text.matchAll(/<!--\s*typecheck-generate:\s*(\S+)\s*-->/g)].map(([, path]) => path),
    }
}

/** A block of declarations only, without an import or a body: a signature. */
export function isSignature(code, language) {
    const source = ts.createSourceFile(`block.${language === 'tsx' ? 'tsx' : 'ts'}`, code, ts.ScriptTarget.Latest, false)
    if (source.statements.length === 0) return false
    return source.statements.every((statement) => {
        switch (statement.kind) {
            case ts.SyntaxKind.InterfaceDeclaration:
            case ts.SyntaxKind.TypeAliasDeclaration:
            case ts.SyntaxKind.EnumDeclaration:
            case ts.SyntaxKind.ModuleDeclaration:
                return true
            case ts.SyntaxKind.FunctionDeclaration:
                return !statement.body
            case ts.SyntaxKind.ClassDeclaration:
                return statement.members.every((member) => !member.body)
            case ts.SyntaxKind.VariableStatement:
                // `export const X = …` is how a page prints an exported constant.
                return (
                    statement.modifiers?.some((modifier) => modifier.kind === ts.SyntaxKind.ExportKeyword) ||
                    statement.declarationList.declarations.every((declaration) => !declaration.initializer)
                )
            default:
                return false
        }
    })
}

/** The top-level names a signature declares. */
function declaredNames(code) {
    const source = ts.createSourceFile('block.ts', code, ts.ScriptTarget.Latest, false)
    return source.statements.flatMap((statement) =>
        ts.isVariableStatement(statement)
            ? statement.declarationList.declarations.map((declaration) => declaration.name.getText(source))
            : statement.name
              ? [statement.name.getText(source)]
              : [],
    )
}

const pageDir = (source) => join(work, relative(repository, source).replace(/\.md$/, '').replace(/[^\w/-]/g, '_'))

const COMPILER_OPTIONS = {
    target: 'ES2022',
    module: 'ESNext',
    moduleResolution: 'Bundler',
    lib: ['ES2023', 'DOM', 'DOM.Iterable'],
    jsx: 'react-jsx',
    strict: true,
    experimentalDecorators: true,
    skipLibCheck: true,
    noEmit: true,
    resolveJsonModule: true,
    types: ['node'],
    typeRoots: [join(documentation, 'node_modules/@types')],
}

function program(files) {
    const config = ts.parseJsonConfigFileContent(
        {compilerOptions: COMPILER_OPTIONS, files: [join(work, 'assets.d.ts'), ...files]},
        ts.sys,
        work,
    )
    return ts.createProgram({rootNames: config.fileNames, options: config.options})
}

/** Which entries export each name, in the order ENTRIES lists them. */
function exportedNames() {
    const specifiers = Object.values(ENTRIES).flat()
    const file = join(work, 'entries.ts')
    writeFileSync(file, specifiers.map((specifier, index) => `import * as m${index} from '${specifier}'`).join('\n'))
    const entries = program([file])
    const checker = entries.getTypeChecker()
    const imports = entries.getSourceFile(file).statements
    return specifiers.map((specifier, index) => {
        const symbol = checker.getSymbolAtLocation(imports[index].moduleSpecifier)
        if (!symbol) throw new Error(`${specifier} does not resolve; build the packages first`)
        return {specifier, names: new Set(checker.getExportsOfModule(symbol).map((exported) => exported.name))}
    })
}

/** The tsconfig.json a project page shows its reader. */
const PROJECT_CONFIG = 'tsconfig.json'

/** The packages the `pnpm add` / `npm install` commands of a page install. */
export function installedPackages(pageBlocks) {
    const installed = new Set()
    for (const block of pageBlocks.filter(({language}) => ['bash', 'sh', 'shell'].includes(language))) {
        const commands = block.code.replace(/\\\n/g, ' ').split('\n')
        for (const command of commands) {
            const words = command.trim().split(/\s+/)
            const at = words.findIndex((word, index) => ['add', 'install', 'i'].includes(word) && ['pnpm', 'npm', 'yarn'].includes(words[index - 1]))
            if (at < 0) continue
            for (const word of words.slice(at + 1)) {
                if (word.startsWith('-')) continue
                // `@scope/name@range` or `name@range` names `@scope/name` or `name`.
                installed.add(word.replace(/(?<=.)@[^/]*$/, ''))
            }
        }
    }
    return installed
}

/** The package a bare import specifier names, or undefined for a relative or built-in one. */
function packageName(specifier) {
    if (specifier.startsWith('.') || specifier.startsWith('node:')) return undefined
    const parts = specifier.split('/')
    return specifier.startsWith('@') ? parts.slice(0, 2).join('/') : parts[0]
}

/**
 * Compiles a project page with the tsconfig.json it shows, and holds the page's
 * install commands to what that project imports and the types it names.
 */
function checkProject({page, dir, installed}, failures) {
    const configPath = join(dir, PROJECT_CONFIG)
    const config = ts.getParsedCommandLineOfConfigFile(configPath, {noEmit: true}, {
        ...ts.sys,
        onUnRecoverableConfigFileDiagnostic: (diagnostic) =>
            failures.push(`${page}: ${PROJECT_CONFIG}: ${ts.flattenDiagnosticMessageText(diagnostic.messageText, '\n')}`),
    })
    if (!config) return []
    for (const error of config.errors)
        failures.push(`${page}: ${PROJECT_CONFIG}: TS${error.code} ${ts.flattenDiagnosticMessageText(error.messageText, '\n')}`)
    for (const types of config.options.types ?? []) {
        // `node` comes from `@types/node`; `vite/client` from `vite` itself.
        const from = types.includes('/') ? packageName(types) : `@types/${types}`
        if (!installed.has(from))
            failures.push(`${page}: ${PROJECT_CONFIG} names the types "${types}", but no install command of the page adds ${from}`)
    }
    const project = ts.createProgram({rootNames: config.fileNames, options: config.options})
    const imported = new Set()
    for (const file of project.getSourceFiles().filter((file) => file.fileName.startsWith(dir)))
        for (const statement of file.statements)
            if ((ts.isImportDeclaration(statement) || ts.isExportDeclaration(statement)) && statement.moduleSpecifier)
                imported.add(packageName(statement.moduleSpecifier.text))
    imported.delete(undefined)
    for (const name of [...imported].sort())
        if (!installed.has(name)) failures.push(`${page}: the project imports ${name}, but no install command of the page adds it`)
    return ts.getPreEmitDiagnostics(project)
}

async function prepare() {
    rmSync(work, {recursive: true, force: true})
    mkdirSync(work, {recursive: true})
    // What a Vite project's `vite/client` types declare for stylesheet imports.
    writeFileSync(join(work, 'assets.d.ts'), "declare module '*.css'\n")
    const samples = []
    const projects = []
    for (const source of SOURCES) {
        if (!existsSync(source)) continue
        const text = readFileSync(source, 'utf8')
        const dir = pageDir(source)
        const page = relative(repository, source)
        const pageBlocks = blocks(text)
        // A project page compiles its examples with its own tsconfig.json.
        const project = pageBlocks.some((block) => block.file === PROJECT_CONFIG) ? dir : undefined
        const sourceDir = project ? join(dir, 'src') : dir
        if (project) {
            mkdirSync(dir, {recursive: true})
            writeFileSync(join(dir, 'package.json'), '{"type": "module"}\n')
        }
        let count = 0
        for (const block of pageBlocks) {
            if (block.file && !TYPESCRIPT.has(block.language)) {
                mkdirSync(dirname(join(dir, block.file)), {recursive: true})
                writeFileSync(join(dir, block.file), block.code)
                continue
            }
            if (!TYPESCRIPT.has(block.language) || block.skip !== undefined) continue
            count++
            const signature = !project && !block.context && !block.file && isSignature(block.code, block.language)
            const extension = signature ? 'd.ts' : block.language === 'tsx' ? 'tsx' : 'ts'
            const file = join(sourceDir, block.file ?? `sample-${String(count).padStart(3, '0')}-L${block.line}.${extension}`)
            mkdirSync(dirname(file), {recursive: true})
            writeFileSync(file, `${block.context}${block.code}\nexport {}\n`)
            samples.push({page, line: block.line, file, signature, project, code: block.code, prefix: block.context.split('\n').length - 1})
        }
        if (project) projects.push({page, dir, installed: installedPackages(pageBlocks)})
        const {generated, generate} = pageDirectives(text)
        for (const path of generated) {
            mkdirSync(sourceDir, {recursive: true})
            cpSync(join(repository, path), join(sourceDir, 'generated'), {recursive: true})
        }
        for (const spec of generate) await runGenerator(join(dir, spec), join(dir, 'generated'))
    }
    return {samples, projects}
}

async function runGenerator(inputPath, outputDir) {
    const require = createRequire(join(documentation, 'package.json'))
    const {CodeGenerator, SilentLogger} = await import(pathToFileURL(require.resolve('@ahoo-wang/wow-generator')).href)
    await new CodeGenerator({inputPath, outputDir, logger: new SilentLogger()}).generate()
}

// A signature compiles as far as its names go: a name it uses must exist.
const UNKNOWN_NAME = new Set([2304, 2503, 2552, 2694, 2724, 2305])

/** Compiles every sample; answers the problems, located in the Markdown source. */
export async function check() {
    const {samples, projects} = await prepare()
    const exported = exportedNames()
    const order = (page) => {
        const first = packageOf(page)
        return [...ENTRIES[first], ...Object.entries(ENTRIES).flatMap(([pkg, entries]) => (pkg === first ? [] : entries))]
    }
    // Signatures import what they use from the first entry that exports it.
    for (const sample of samples.filter(({signature}) => signature)) {
        const declared = new Set(declaredNames(sample.code))
        const used = new Set([...sample.code.matchAll(/\b[A-Za-z_$][\w$]*\b/g)].map(([name]) => name))
        const imports = new Map()
        for (const name of used) {
            if (declared.has(name)) continue
            const entry = order(sample.page)
                .map((specifier) => exported.find((candidate) => candidate.specifier === specifier))
                .find((candidate) => candidate.names.has(name))
            if (!entry) continue
            if (!imports.has(entry.specifier)) imports.set(entry.specifier, [])
            imports.get(entry.specifier).push(name)
        }
        const header = [...imports].map(([specifier, names]) => `import type {${names.join(', ')}} from '${specifier}'`)
        sample.prefix = header.length
        writeFileSync(sample.file, `${header.map((line) => `${line}\n`).join('')}${sample.code}\nexport {}\n`)
        const own = ENTRIES[packageOf(sample.page)].map((specifier) => exported.find((candidate) => candidate.specifier === specifier))
        sample.missing = [...declared].filter((name) => !own.some((entry) => entry.names.has(name)))
    }
    const byFile = new Map(samples.map((sample) => [sample.file, sample]))
    const failures = []
    for (const sample of samples)
        for (const name of sample.missing ?? [])
            failures.push(`${sample.page}:${sample.line}: ${name} is documented but ${packageOf(sample.page)} does not export it`)
    const diagnostics = [
        ...ts.getPreEmitDiagnostics(program(samples.filter(({project}) => !project).map(({file}) => file))),
        ...projects.flatMap((project) => checkProject(project, failures)),
    ]
    for (const diagnostic of diagnostics) {
        const message = ts.flattenDiagnosticMessageText(diagnostic.messageText, '\n')
        const sample = diagnostic.file && byFile.get(diagnostic.file.fileName)
        if (!sample) {
            failures.push(diagnostic.file ? `${relative(work, diagnostic.file.fileName)}: TS${diagnostic.code} ${message}` : message)
            continue
        }
        if (sample.signature && !UNKNOWN_NAME.has(diagnostic.code)) continue
        const {line} = diagnostic.file.getLineAndCharacterOfPosition(diagnostic.start ?? 0)
        const at = line - sample.prefix
        failures.push(`${sample.page}:${at < 0 ? `${sample.line} (context)` : sample.line + 1 + at}: TS${diagnostic.code} ${message}`)
    }
    return {samples, projects, failures}
}

/**
 * The Skill whose samples are fragments (a call without its setup, a signature
 * with a body) and are not compiled: every name they import from a package
 * entry must still be exported by it.
 */
export const IMPORT_SOURCES = markdown(join(repository, 'skills', 'wow-client')).sort()

/**
 * Skills the import check holds to nothing yet, each with its owner. An entry
 * is temporary: the test fails once its Skill imports only exported names, so
 * the exception cannot outlive the work that removes it.
 */
export const IMPORT_EXCEPTIONS = []

/** The `import { … } from '<entry>'` names of IMPORT_SOURCES that their entry does not export. */
export function importProblems() {
    mkdirSync(work, {recursive: true})
    writeFileSync(join(work, 'assets.d.ts'), "declare module '*.css'\n")
    const exported = exportedNames()
    const problems = []
    let imports = 0
    for (const source of IMPORT_SOURCES) {
        const page = relative(repository, source)
        for (const block of blocks(readFileSync(source, 'utf8'))) {
            if (!TYPESCRIPT.has(block.language)) continue
            const file = ts.createSourceFile(`block.${block.language === 'tsx' ? 'tsx' : 'ts'}`, block.code, ts.ScriptTarget.Latest, true)
            for (const statement of file.statements) {
                if (!ts.isImportDeclaration(statement) && !ts.isExportDeclaration(statement)) continue
                if (!statement.moduleSpecifier || !ts.isStringLiteral(statement.moduleSpecifier)) continue
                const specifier = statement.moduleSpecifier.text
                // Relative imports name generated code; other packages (fetcher-wow in a before/after) are not ours.
                if (!/^@ahoo-wang\/wow-/.test(specifier) && !ENTRIES.fetcher.includes(specifier)) continue
                const line = block.line + 1 + file.getLineAndCharacterOfPosition(statement.getStart()).line
                const entry = exported.find((candidate) => candidate.specifier === specifier)
                if (!entry) {
                    problems.push(`${page}:${line}: ${specifier} is not a package entry`)
                    continue
                }
                const clause = ts.isImportDeclaration(statement) ? statement.importClause?.namedBindings : statement.exportClause
                if (!clause || (!ts.isNamedImports(clause) && !ts.isNamedExports(clause))) continue
                for (const element of clause.elements) {
                    imports++
                    const name = (element.propertyName ?? element.name).text
                    if (!entry.names.has(name)) problems.push(`${page}:${line}: ${specifier} does not export ${name}`)
                }
            }
        }
    }
    return {imports, problems}
}

/** The skipped samples, with the reason each gives. */
export function skipped() {
    return SOURCES.filter(existsSync).flatMap((source) =>
        blocks(readFileSync(source, 'utf8'))
            .filter((block) => TYPESCRIPT.has(block.language) && block.skip !== undefined)
            .map((block) => ({page: relative(repository, source), line: block.line, reason: block.skip})),
    )
}

export const built = (pkg) => existsSync(join(repository, 'typescript', pkg, 'dist'))

// `node documentation/test/typescript-samples.mjs` prints every problem.
if (process.argv[1] === fileURLToPath(import.meta.url)) {
    const {samples, failures} = await check()
    for (const failure of failures) console.log(failure)
    const signatures = samples.filter(({signature}) => signature).length
    console.log(
        `${samples.length - signatures} examples, ${signatures} signatures, ${skipped().length} skipped, ${failures.length} problems`,
    )
    process.exitCode = failures.length ? 1 : 0
}
