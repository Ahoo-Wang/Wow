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

import { dirname, isAbsolute, join, relative, resolve, sep } from 'path';
import type { Project, SourceFile } from 'ts-morph';
import { ts } from 'ts-morph';
import { errorMessage, GeneratorError } from '../api/errors';
import { combinePaths } from '../naming/paths';

/** The manifest that records the files a generation wrote, and their hashes. */
export const GENERATION_MANIFEST = '.wow-generator.json';

/**
 * The version of the manifest format this generator reads and writes. A
 * change a reader of this version would misread bumps it; see section 3 of
 * docs/design/architecture.md.
 */
export const MANIFEST_VERSION = 1;

/**
 * The output directory of one generation: which files it owns, which of the
 * files an earlier run wrote it may remove, and writing them.
 *
 * The manifest (`.wow-generator.json`) records every file a run wrote and
 * the hash it wrote. Files emitted by this run replace whatever sits at the
 * same path. A file of the last run that this run does not write is stale; it
 * is removed only if its bytes are still the ones recorded, so a hand-edited
 * stale file is preserved. Unrelated files at paths this run does not emit
 * are never touched.
 *
 * One store per run: {@link open} reads the manifest, {@link claim} hands
 * out the files the run writes, {@link commit} writes them, removes the stale
 * ones and writes the new manifest.
 *
 * Before it changes anything, a commit records what it is about to write: the
 * manifest gains `pending`, each path the run writes with the hash it will
 * write, beside the last run's `files`. A run that stops part way (Ctrl-C, a
 * file that cannot be written) leaves that record, so the next run takes
 * every file the stopped run wrote whole as the generator's: it rewrites it,
 * or removes it when it is still as written, and `--check` reports it. A file
 * whose write was cut short holds none of the recorded hashes, so a run that
 * no longer generates it keeps it as edited by hand.
 */
export class OutputStore {
  /** The files this run writes, by absolute path. */
  private readonly written = new Set<string>();
  /** Files of the last run this run does not write and may remove. */
  private readonly stale = new Set<string>();

  private constructor(
    private readonly project: Project,
    /** The output directory as the caller named it. */
    private readonly outputPath: string,
    /** The output directory, absolute. */
    private readonly outputDir: string,
    /**
     * The files of the last run, and of any stopped run it records as
     * pending, with each hash a file there may have been written with.
     */
    private readonly previous: ReadonlyMap<string, readonly string[]>,
    /** The manifest's `files`, the last complete run's, by absolute path. */
    private readonly recorded: ReadonlyMap<string, string>,
    /** The manifest's `pending`, what stopped runs may have written, by absolute path. */
    private readonly pending: ReadonlyMap<string, readonly string[]>,
  ) {}

  /**
   * Reads the manifest of an output directory and takes the files it names
   * out of the project: a run writes its files afresh.
   *
   * @param project - The project the run writes into
   * @param outputDir - The output directory, absolute or relative to the
   * project's working directory
   * @param last - The store of the last run into the same project, whose
   * files, written or only drafted, leave the project too
   * @throws GeneratorError (`output`) when the manifest cannot be parsed, was
   * written by a newer generator, is not one, or names a file outside the
   * output directory, in `files` or in `pending`
   */
  static open(
    project: Project,
    outputDir: string,
    last?: OutputStore,
  ): OutputStore {
    const fs = project.getFileSystem();
    const outputPath = outputDir;
    outputDir = resolve(fs.getCurrentDirectory(), outputDir);
    const manifestPath = join(outputDir, GENERATION_MANIFEST);
    const previous = new Map<string, string[]>();
    const recorded = new Map<string, string>();
    const pending = new Map<string, string[]>();
    if (fs.fileExistsSync(manifestPath)) {
      const manifest = readManifest(
        manifestPath,
        fs.readFileSync(manifestPath),
      );
      const entry = (path: string, hashes: unknown[]): string => {
        const fileName = resolve(outputDir, path);
        assertWithinOutputDir(outputDir, fileName);
        if (
          isAbsolute(path) ||
          !path.endsWith('.ts') ||
          hashes.length === 0 ||
          hashes.some(hash => typeof hash !== 'string' || !isHash(hash))
        ) {
          throw new GeneratorError(
            'output',
            `Invalid generated file entry in ${manifestPath}: ${path}`,
          );
        }
        previous.set(fileName, [
          ...(previous.get(fileName) ?? []),
          ...(hashes as string[]),
        ]);
        return fileName;
      };
      for (const [path, hash] of Object.entries(manifest.files)) {
        recorded.set(entry(path, [hash]), hash as string);
      }
      for (const [path, hashes] of Object.entries(manifest.pending ?? {})) {
        const fileName = entry(path, Array.isArray(hashes) ? hashes : []);
        pending.set(fileName, [
          ...(pending.get(fileName) ?? []),
          ...(hashes as string[]),
        ]);
      }
    }
    // Looked up by the files the project holds, not by path: where the file
    // system ignores case, ts-morph remembers the case of a path it is asked
    // for, and a file this run creates under that path in another case
    // would take the old case.
    const leaving = new Set([...(last?.written ?? []), ...previous.keys()]);
    for (const file of project.getSourceFiles()) {
      if (leaving.has(file.getFilePath())) file.forget();
    }
    return new OutputStore(
      project,
      outputPath,
      outputDir,
      previous,
      recorded,
      pending,
    );
  }

  /** The files this run writes, by absolute path. */
  get files(): ReadonlySet<string> {
    return this.written;
  }

  /**
   * The source file of a path under a directory of the output, claimed for
   * this run: the first claim empties it, and {@link commit} writes it.
   *
   * @param filePath - The path, relative to `directory`
   * @param directory - The output directory as the caller named it, or a
   * directory under it
   * @throws GeneratorError (`output`) when the path resolves outside it
   */
  claim(filePath: string, directory: string = this.outputPath): SourceFile {
    const fileName = combinePaths(directory, filePath);
    assertWithinOutputDir(directory, fileName);
    const file =
      this.project.getSourceFile(fileName) ??
      this.project.createSourceFile(fileName, '', { overwrite: true });
    const path = file.getFilePath();
    if (!this.written.has(path)) {
      file.removeText();
      this.written.add(path);
    }
    return file;
  }

  /**
   * Takes the files of the last run this run does not write out of the
   * project, when they are still as that run wrote them, so the indexes do
   * not export them; {@link commit} removes them. Nothing on disk changes.
   */
  forgetStale(): void {
    for (const path of this.previous.keys()) {
      if (!this.written.has(path) && this.isUnchanged(path)) {
        this.stale.add(path);
      }
    }
    // By exact path: a file this run writes may differ from a stale one only
    // in case, which ts-morph matches where the file system ignores case.
    for (const file of this.project.getSourceFiles()) {
      if (this.stale.has(file.getFilePath())) file.forget();
    }
  }

  /**
   * Records the files this run is about to write in the manifest's `pending`,
   * then writes them, then removes the stale ones that are still as the last
   * run wrote them, then writes the manifest, which names this run's files
   * and nothing pending. A stale file this run writes again under a name that
   * differs only in case is removed before the writing instead.
   *
   * @param signal - Stops the run after the files are written: nothing is
   * removed and the manifest keeps the last run's files with this run's as
   * pending, so the next run takes the files it wrote whole as the
   * generator's
   * @throws GeneratorError (`output`) when writing or removing a file fails;
   * the signal's reason when it was aborted
   */
  async commit(signal?: AbortSignal): Promise<void> {
    signal?.throwIfAborted();
    const fs = this.project.getFileSystem();
    const manifestPath = join(this.outputDir, GENERATION_MANIFEST);
    const intent = this.intentText();
    if (intent !== undefined) {
      await this.writeManifest(manifestPath, intent);
    }
    // A stale file whose path differs from a written one only in case is the
    // same file where the file system ignores case (macOS, Windows): writing
    // first would keep the old name, and removing it after would remove the
    // new file. It goes first, so the new name is the one on disk.
    const written = new Set([...this.written].map(path => path.toLowerCase()));
    for (const path of this.stale) {
      if (
        !this.written.has(path) &&
        written.has(path.toLowerCase()) &&
        this.isUnchanged(path)
      ) {
        await attempt('delete', path, () => fs.delete(path));
        this.stale.delete(path);
      }
    }
    const files = [...this.written]
      .sort()
      .map(path => this.project.getSourceFileOrThrow(path));
    const saved = await Promise.allSettled(files.map(file => file.save()));
    saved.forEach((result, index) => {
      if (result.status === 'rejected') {
        throw outputFailure('write', files[index].getFilePath(), result.reason);
      }
    });
    signal?.throwIfAborted();
    for (const path of this.stale) {
      if (!this.written.has(path) && this.isUnchanged(path)) {
        await attempt('delete', path, () => fs.delete(path));
        await this.removeEmptied(dirname(path));
      }
    }
    const manifest = this.manifestText(
      files.map(file => [
        file.getFilePath(),
        fs.readFileSync(file.getFilePath()),
      ]),
    );
    await this.writeManifest(manifestPath, manifest);
  }

  /**
   * What {@link commit} would change, read and never written: the paths,
   * relative to the output directory and sorted, of each file this run
   * writes whose bytes on disk differ or that is missing; of each file of
   * the last run's manifest that this run no longer writes and that is still
   * on disk, whether {@link commit} would remove it or keep it as hand-edited
   * (either way the directory is not what a generation holds); and of the
   * manifest, when the one it would write differs from the one on disk. A
   * file the manifest does not name is never compared, as {@link commit}
   * never touches it. Empty when the directory is what a run would leave.
   */
  differences(): string[] {
    const fs = this.project.getFileSystem();
    const different: string[] = [];
    const files = [...this.written].sort().map(path => {
      const text = this.project.getSourceFileOrThrow(path).getFullText();
      if (!fs.fileExistsSync(path) || lf(fs.readFileSync(path)) !== text)
        different.push(path);
      return [path, text] as const;
    });
    for (const path of this.previous.keys()) {
      if (!this.written.has(path) && fs.fileExistsSync(path))
        different.push(path);
    }
    const manifestPath = join(this.outputDir, GENERATION_MANIFEST);
    if (
      !fs.fileExistsSync(manifestPath) ||
      lf(fs.readFileSync(manifestPath)) !== this.manifestText(files)
    ) {
      different.push(manifestPath);
    }
    return different.map(path => this.relativePath(path)).sort();
  }

  /** The manifest recording [files], each by its absolute path and the text it holds, in that order. */
  private manifestText(files: readonly (readonly [string, string])[]): string {
    return (
      JSON.stringify(
        {
          version: MANIFEST_VERSION,
          files: Object.fromEntries(
            files.map(([path, text]) => [
              this.relativePath(path),
              fileHash(text),
            ]),
          ),
        },
        null,
        2,
      ) + '\n'
    );
  }

  /**
   * The manifest a commit writes before it changes anything: the last
   * complete run's `files` as they are, and `pending`, every hash a file may
   * hold once this run or a stopped run before it wrote it, besides the one
   * `files` records. Undefined when nothing is pending, as when this run
   * writes only what the last one recorded.
   */
  private intentText(): string | undefined {
    const hashes = new Map<string, Set<string>>();
    const add = (path: string, hash: string) => {
      if (this.recorded.get(path) === hash) return;
      const set = hashes.get(path) ?? new Set<string>();
      hashes.set(path, set.add(hash));
    };
    for (const [path, known] of this.previous) {
      for (const hash of known) add(path, hash);
    }
    for (const path of this.written) {
      add(
        path,
        fileHash(this.project.getSourceFileOrThrow(path).getFullText()),
      );
    }
    if (hashes.size === 0) return undefined;
    const entries = (paths: Iterable<string>) =>
      [...paths].sort().map(path => [this.relativePath(path), path] as const);
    return (
      JSON.stringify(
        {
          version: MANIFEST_VERSION,
          files: Object.fromEntries(
            entries(this.recorded.keys()).map(([relativePath, path]) => [
              relativePath,
              this.recorded.get(path),
            ]),
          ),
          pending: Object.fromEntries(
            entries(hashes.keys()).map(([relativePath, path]) => [
              relativePath,
              [...hashes.get(path)!].sort(),
            ]),
          ),
        },
        null,
        2,
      ) + '\n'
    );
  }

  /**
   * Writes the manifest whole or not at all: to a sibling file first, then
   * moved over it, so a write that fails part way (a full disk) leaves the
   * manifest as it was, not cut short, and the next run can read it. The
   * sibling is removed when the write fails.
   */
  private async writeManifest(manifestPath: string, text: string) {
    const fs = this.project.getFileSystem();
    const partial = `${manifestPath}.partial`;
    await attempt('write', manifestPath, async () => {
      fs.mkdirSync(this.outputDir);
      try {
        await fs.writeFile(partial, text);
        await fs.move(partial, manifestPath);
      } catch (error) {
        if (fs.fileExistsSync(partial))
          await fs.delete(partial).catch(() => {});
        throw error;
      }
    });
  }

  /** [path], absolute, relative to the output directory and written with `/`. */
  private relativePath(path: string): string {
    return relative(this.outputDir, path).split(sep).join('/');
  }

  /**
   * Removes `directory`, a directory a removal of the last run's file left
   * behind, when nothing is left in it, then each parent it empties in turn,
   * up to the output directory, which stays. A directory that holds anything,
   * a hand-written file say, is kept.
   */
  private async removeEmptied(directory: string): Promise<void> {
    const fs = this.project.getFileSystem();
    const root = resolve(this.outputDir);
    for (
      let current = resolve(directory);
      current !== root && current.startsWith(root + sep);
      current = dirname(current)
    ) {
      if (!fs.directoryExistsSync(current) || fs.readDirSync(current).length)
        return;
      await attempt('delete', current, () => fs.delete(current));
    }
  }

  /**
   * Tells whether a file of the last run, or of a stopped run it records as
   * pending, is still as the generator wrote it: present, inside the output
   * directory once links are followed, and of one of the hashes the manifest
   * records for it. A byte order mark is not a change of a file a stopped
   * run wrote, as the writing keeps one the file had and `pending` holds the
   * hash of the text without it; to a file of `files`, recorded as written,
   * it is an edit.
   */
  private isUnchanged(path: string): boolean {
    const fs = this.project.getFileSystem();
    if (!fs.fileExistsSync(path)) return false;
    assertWithinOutputDir(
      fs.realpathSync(this.outputDir),
      fs.realpathSync(path),
    );
    const text = fs.readFileSync(path);
    return (
      (this.previous.get(path) ?? []).includes(fileHash(text)) ||
      (text.startsWith('\uFEFF') &&
        (this.pending.get(path) ?? []).includes(fileHash(text.slice(1))))
    );
  }
}

/**
 * Parses the text of a manifest, telling apart the failures a user resolves
 * differently: a file that is not JSON (a merge conflict, most often), one a
 * newer generator wrote, and one that is not a manifest at all.
 *
 * @throws GeneratorError (`output`) naming the manifest and what to do
 */
function readManifest(
  manifestPath: string,
  text: string,
): { files: Record<string, unknown>; pending?: Record<string, unknown> } {
  const remedy =
    'delete it; without it this run cannot remove the stale files of the last run';
  let manifest;
  try {
    manifest = JSON.parse(text);
  } catch (error) {
    throw new GeneratorError(
      'output',
      `Cannot parse the generation manifest ${manifestPath}: ${errorMessage(error)}. Resolve the merge conflict in it if it has one, or ${remedy}.`,
      { cause: error },
    );
  }
  const version = manifest?.version;
  if (
    typeof version === 'number' &&
    Number.isInteger(version) &&
    version > MANIFEST_VERSION
  ) {
    throw new GeneratorError(
      'output',
      `The generation manifest ${manifestPath} was written by a newer wow-generator (manifest version ${version}); this one reads version ${MANIFEST_VERSION}. Upgrade wow-generator.`,
    );
  }
  if (
    version !== MANIFEST_VERSION ||
    !isRecord(manifest.files) ||
    (manifest.pending !== undefined && !isRecord(manifest.pending))
  ) {
    throw new GeneratorError(
      'output',
      `Invalid generation manifest ${manifestPath}: expected "version": ${MANIFEST_VERSION}, a "files" object and, when present, a "pending" object. Restore it from version control, or ${remedy}.`,
    );
  }
  return manifest;
}

/** Tells whether `value` is a JSON object, not an array or null. */
function isRecord(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === 'object' && !Array.isArray(value);
}

/** Tells whether `value` is a SHA-256 in lowercase hexadecimal. */
function isHash(value: string): boolean {
  return /^[a-f0-9]{64}$/.test(value);
}

/**
 * The SHA-256 of `text` with its line ends written `\n`: a checkout that
 * writes them `\r\n` (Git's `autocrlf`) holds the same file.
 */
function fileHash(text: string): string {
  if (!ts.sys.createSHA256Hash) {
    throw new Error('SHA-256 hashing is unavailable in this environment.');
  }
  return ts.sys.createSHA256Hash(lf(text));
}

/** `text` with each line end, `\r\n` or `\r`, written `\n`, as the generator writes it. */
function lf(text: string): string {
  return text.replace(/\r\n?/g, '\n');
}

/**
 * Reports a failure to change the output directory as an `output` error the
 * user can act on, keeping one that already is a {@link GeneratorError}.
 */
function outputFailure(
  action: 'write' | 'delete',
  path: string,
  error: unknown,
): GeneratorError {
  if (error instanceof GeneratorError) return error;
  return new GeneratorError(
    'output',
    `Cannot ${action} ${path}: ${errorMessage(error)}`,
    { cause: error },
  );
}

async function attempt(
  action: 'write' | 'delete',
  path: string,
  change: () => void | Promise<void>,
): Promise<void> {
  try {
    await change();
  } catch (error) {
    throw outputFailure(action, path, error);
  }
}

/**
 * Guards against path traversal: `filePath` derives from a (possibly remote /
 * attacker-controlled) OpenAPI schema key. After joining with `outputDir`, the
 * resolved path must remain INSIDE `outputDir` — otherwise a key like
 * `../../etc/cron.d/pwn` would let `createSourceFile` write or clobber files
 * outside the output directory.
 *
 * `fileName` is the value actually handed to ts-morph (`combinePaths(outputDir,
 * filePath)`), so it is what gets written. We resolve THAT path (not a second
 * join against outputDir) and verify it stays under outputDir — otherwise the
 * checked path and the written path can diverge for relative outputDir values.
 *
 * @throws GeneratorError (`output`) if the resolved path escapes `outputDir`
 */
function assertWithinOutputDir(outputDir: string, fileName: string): void {
  // `combinePaths` yields a URL-style path (forward slashes); normalize to the
  // platform filesystem path before resolving.
  const normalized = fileName.split('/').join(sep);
  const base = resolve(outputDir);
  // fileName already includes the outputDir prefix (it is the write target),
  // so resolve it directly (relative to cwd, or absolute as-is) — do NOT join
  // base again, which would double the prefix and check the wrong location.
  const target = resolve(normalized);
  const rel = relative(base, target);
  // An empty relative path means target === base (a directory, not a file);
  // a path starting with '..' or an absolute path escapes the base.
  const escapes = rel === '' || rel.startsWith('..') || isAbsolute(rel);
  if (escapes) {
    throw new GeneratorError(
      'output',
      `Path traversal detected: "${fileName}" resolves outside the output directory "${outputDir}".`,
    );
  }
}
