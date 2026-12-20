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
 * The output of one run: claiming files, and what a commit writes, removes
 * and records. Regenerating over earlier output on disk is held by
 * test/output/regeneration.test.ts.
 */

import { Project } from 'ts-morph';
import { describe, expect, it } from 'vitest';
import { GeneratorError } from '../../src/api/errors';
import {
  GENERATION_MANIFEST,
  MANIFEST_VERSION,
  OutputStore,
} from '../../src/output/outputStore';

function project(): Project {
  return new Project({ useInMemoryFileSystem: true });
}

/** Commits one file, as a run that wrote it. */
async function commitOnce(target: Project, text: string) {
  const store = OutputStore.open(target, '/output');
  store.claim('models/types.ts').addStatements(text);
  store.forgetStale();
  await store.commit();
  return store;
}

describe('OutputStore', () => {
  describe('claim', () => {
    it('creates the file under the output directory, empty, and owns it', () => {
      const target = project();
      target.createSourceFile('/output/models/types.ts', 'stale text');
      const store = OutputStore.open(target, '/output');

      const file = store.claim('models/types.ts');

      expect(file.getFilePath()).toBe('/output/models/types.ts');
      expect(file.getFullText()).toBe('');
      expect([...store.files]).toEqual(['/output/models/types.ts']);
    });

    it('hands out the same file on a second claim, keeping what was written', () => {
      const store = OutputStore.open(project(), '/output');
      store.claim('models/types.ts').addStatements('export type A = 1;');

      const again = store.claim('models/types.ts');

      expect(again.getFullText()).toContain('export type A = 1;');
    });

    it('claims a file of a directory under the output', () => {
      const store = OutputStore.open(project(), '/output');
      expect(store.claim('index.ts', '/output/models').getFilePath()).toBe(
        '/output/models/index.ts',
      );
    });

    // `filePath` derives from a (possibly remote, attacker-controlled)
    // OpenAPI schema key: a key like "../../etc/cron.d/pwn" must not write or
    // clobber a file outside the output directory.
    it('rejects a path that escapes the output directory', () => {
      const target = project();
      const store = OutputStore.open(target, '/output');

      expect(() => store.claim('../../../etc/passwd')).toThrow(GeneratorError);
      expect(() => store.claim('../../../etc/passwd')).toThrow(
        'Path traversal detected',
      );
      expect(target.getSourceFiles()).toEqual([]);
    });

    // With a relative output directory (`src/generated`), the check once
    // joined the base twice, so the path it checked was not the path written.
    it('rejects a path that escapes a relative output directory', () => {
      const target = project();
      const store = OutputStore.open(target, 'src/generated');

      expect(() => store.claim('../../etc/evil')).toThrow(GeneratorError);
      expect(target.getSourceFiles()).toEqual([]);
    });
  });

  describe('commit', () => {
    it('writes the files and records their hashes', async () => {
      const target = project();
      await commitOnce(target, 'export type A = 1;');
      const fs = target.getFileSystem();

      expect(fs.readFileSync('/output/models/types.ts')).toBe(
        'export type A = 1;\n',
      );
      const manifest = JSON.parse(
        fs.readFileSync(`/output/${GENERATION_MANIFEST}`),
      );
      expect(manifest.version).toBe(1);
      expect(Object.keys(manifest.files)).toEqual(['models/types.ts']);
      expect(manifest.files['models/types.ts']).toMatch(/^[a-f0-9]{64}$/);
    });

    it('removes a file of the last run this run does not write, when it is unchanged', async () => {
      const target = project();
      await commitOnce(target, 'export type A = 1;');
      const store = OutputStore.open(target, '/output');
      store.claim('other/types.ts').addStatements('export type B = 2;');
      store.forgetStale();

      await store.commit();

      const fs = target.getFileSystem();
      expect(fs.fileExistsSync('/output/models/types.ts')).toBe(false);
      expect(
        Object.keys(
          JSON.parse(fs.readFileSync(`/output/${GENERATION_MANIFEST}`)).files,
        ),
      ).toEqual(['other/types.ts']);
    });

    it('stops after writing when interrupted: it removes nothing and keeps the last files, with its own pending', async () => {
      const target = project();
      await commitOnce(target, 'export type A = 1;');
      const fs = target.getFileSystem();
      const last = JSON.parse(
        fs.readFileSync(`/output/${GENERATION_MANIFEST}`),
      );
      const store = OutputStore.open(target, '/output');
      store.claim('other/types.ts').addStatements('export type B = 2;');
      store.forgetStale();
      const interruption = new AbortController();
      const saving = store.commit(interruption.signal);
      interruption.abort();

      await expect(saving).rejects.toBe(interruption.signal.reason);

      expect(fs.readFileSync('/output/other/types.ts')).toBe(
        'export type B = 2;\n',
      );
      expect(fs.fileExistsSync('/output/models/types.ts')).toBe(true);
      const manifest = JSON.parse(
        fs.readFileSync(`/output/${GENERATION_MANIFEST}`),
      );
      expect(manifest.files).toEqual(last.files);
      expect(Object.keys(manifest.pending)).toEqual(['other/types.ts']);
      expect(manifest.pending['other/types.ts']).toEqual([
        expect.stringMatching(/^[a-f0-9]{64}$/),
      ]);
    });

    /** Commits `files`, path to text, and interrupts the commit once it starts. */
    async function interrupted(target: Project, files: Record<string, string>) {
      const store = OutputStore.open(target, '/output');
      for (const [path, text] of Object.entries(files)) {
        store.claim(path).addStatements(text);
      }
      store.forgetStale();
      const interruption = new AbortController();
      const saving = store.commit(interruption.signal);
      interruption.abort();
      await expect(saving).rejects.toBe(interruption.signal.reason);
    }

    it("takes a file an interrupted run created as the generator's: the next run with other files reports it, then removes it", async () => {
      const target = project();
      await commitOnce(target, 'export type A = 1;');
      await interrupted(target, { 'refund/types.ts': 'export type R = 1;' });
      const fs = target.getFileSystem();
      expect(fs.fileExistsSync('/output/refund/types.ts')).toBe(true);

      const check = OutputStore.open(target, '/output');
      check.claim('models/types.ts').addStatements('export type A = 1;');
      check.forgetStale();
      expect(check.differences()).toEqual([
        GENERATION_MANIFEST,
        'refund/types.ts',
      ]);
      await commitOnce(target, 'export type A = 1;');

      expect(fs.fileExistsSync('/output/refund/types.ts')).toBe(false);
      expect(fs.directoryExistsSync('/output/refund')).toBe(false);
      const manifest = JSON.parse(
        fs.readFileSync(`/output/${GENERATION_MANIFEST}`),
      );
      expect(Object.keys(manifest.files)).toEqual(['models/types.ts']);
      expect(manifest.pending).toBeUndefined();
      const after = OutputStore.open(target, '/output');
      after.claim('models/types.ts').addStatements('export type A = 1;');
      after.forgetStale();
      expect(after.differences()).toEqual([]);
    });

    it("takes a file of the last run that an interrupted run rewrote as the generator's, not as edited by hand", async () => {
      const target = project();
      await commitOnce(target, 'export type A = 1;');
      await interrupted(target, { 'models/types.ts': 'export type A = 2;' });
      const fs = target.getFileSystem();
      expect(fs.readFileSync('/output/models/types.ts')).toBe(
        'export type A = 2;\n',
      );

      const store = OutputStore.open(target, '/output');
      store.claim('other/types.ts').addStatements('export type B = 2;');
      store.forgetStale();
      await store.commit();

      expect(fs.fileExistsSync('/output/models/types.ts')).toBe(false);
      expect(
        Object.keys(
          JSON.parse(fs.readFileSync(`/output/${GENERATION_MANIFEST}`)).files,
        ),
      ).toEqual(['other/types.ts']);
    });

    it('keeps what every interrupted run wrote pending until a run finishes', async () => {
      const target = project();
      await commitOnce(target, 'export type A = 1;');
      await interrupted(target, { 'first/types.ts': 'export type F = 1;' });
      await interrupted(target, { 'second/types.ts': 'export type S = 1;' });
      const fs = target.getFileSystem();
      expect(
        Object.keys(
          JSON.parse(fs.readFileSync(`/output/${GENERATION_MANIFEST}`)).pending,
        ),
      ).toEqual(['first/types.ts', 'second/types.ts']);

      await commitOnce(target, 'export type A = 1;');

      expect(fs.fileExistsSync('/output/first/types.ts')).toBe(false);
      expect(fs.fileExistsSync('/output/second/types.ts')).toBe(false);
    });

    it("takes a file an interrupted run wrote keeping a byte order mark as the generator's", async () => {
      const target = project();
      target.createSourceFile(
        '/output/refund/types.ts',
        '\uFEFFexport type R = 0;',
      );
      await target.save();
      await interrupted(target, { 'refund/types.ts': 'export type R = 1;' });
      const fs = target.getFileSystem();
      expect(fs.readFileSync('/output/refund/types.ts')).toBe(
        '\uFEFFexport type R = 1;\n',
      );

      await commitOnce(target, 'export type A = 1;');

      expect(fs.fileExistsSync('/output/refund/types.ts')).toBe(false);
    });

    it('keeps a stale file of the last run to which a byte order mark was added, as edited by hand', async () => {
      const target = project();
      await commitOnce(target, 'export type A = 1;');
      const fs = target.getFileSystem();
      const edited = '\uFEFF' + fs.readFileSync('/output/models/types.ts');
      fs.writeFileSync('/output/models/types.ts', edited);

      const store = OutputStore.open(target, '/output');
      store.claim('other/types.ts').addStatements('export type B = 2;');
      store.forgetStale();
      await store.commit();

      expect(fs.readFileSync('/output/models/types.ts')).toBe(edited);
    });

    it('keeps a file at a pending path that holds none of the recorded bytes, as edited by hand', async () => {
      const target = project();
      await commitOnce(target, 'export type A = 1;');
      await interrupted(target, { 'refund/types.ts': 'export type R = 1;' });
      const fs = target.getFileSystem();
      fs.writeFileSync('/output/refund/types.ts', 'export type Mine = 1;\n');

      await commitOnce(target, 'export type A = 1;');

      expect(fs.readFileSync('/output/refund/types.ts')).toBe(
        'export type Mine = 1;\n',
      );
    });

    it('records a run that adds a file before its first write, with the file pending', async () => {
      const target = project();
      await commitOnce(target, 'export type A = 1;');
      const fs = target.getFileSystem();
      const last = JSON.parse(
        fs.readFileSync(`/output/${GENERATION_MANIFEST}`),
      );
      const writes: [string, string][] = [];
      const writeFile = fs.writeFile.bind(fs);
      fs.writeFile = async (path, text) => {
        writes.push([path, text]);
        await writeFile(path, text);
      };
      const store = OutputStore.open(target, '/output');
      store.claim('models/types.ts').addStatements('export type A = 1;');
      store.claim('refund/types.ts').addStatements('export type R = 1;');
      store.forgetStale();

      await store.commit();

      expect(writes.map(([path]) => path)).toEqual([
        `/output/${GENERATION_MANIFEST}.partial`,
        '/output/models/types.ts',
        '/output/refund/types.ts',
        `/output/${GENERATION_MANIFEST}.partial`,
      ]);
      const record = JSON.parse(writes[0][1]);
      expect(record.files).toEqual(last.files);
      expect(Object.keys(record.pending)).toEqual(['refund/types.ts']);
      expect(
        JSON.parse(fs.readFileSync(`/output/${GENERATION_MANIFEST}`)).files[
          'refund/types.ts'
        ],
      ).toEqual(record.pending['refund/types.ts'][0]);
    });

    it('writes no pending record when it writes only what the last run recorded', async () => {
      const target = project();
      await commitOnce(target, 'export type A = 1;');
      const fs = target.getFileSystem();
      const manifest = fs.readFileSync(`/output/${GENERATION_MANIFEST}`);
      const writes: string[] = [];
      const writeFile = fs.writeFile.bind(fs);
      fs.writeFile = async (path, text) => {
        writes.push(path);
        await writeFile(path, text);
      };

      await commitOnce(target, 'export type A = 1;');

      expect(writes).toEqual([
        '/output/models/types.ts',
        `/output/${GENERATION_MANIFEST}.partial`,
      ]);
      expect(fs.readFileSync(`/output/${GENERATION_MANIFEST}`)).toBe(manifest);
    });

    it.each([
      ['the record of what it is about to write', 'export type B = 2;'],
      ['the manifest of the finished run', 'export type A = 1;'],
    ])(
      'leaves the manifest whole when writing %s fails part way, and the next run works',
      async (_, text) => {
        const target = project();
        await commitOnce(target, 'export type A = 1;');
        const fs = target.getFileSystem();
        const manifest = fs.readFileSync(`/output/${GENERATION_MANIFEST}`);
        const writeFile = fs.writeFile.bind(fs);
        // A full disk: the manifest's bytes are cut short, then the write fails.
        fs.writeFile = async (path, content) => {
          if (path.includes(GENERATION_MANIFEST)) {
            fs.writeFileSync(path, content.slice(0, 40));
            throw new Error('ENOSPC: no space left on device');
          }
          await writeFile(path, content);
        };
        const store = OutputStore.open(target, '/output');
        store.claim('models/types.ts').addStatements(text);
        store.forgetStale();

        await expect(store.commit()).rejects.toThrow(
          `Cannot write /output/${GENERATION_MANIFEST}: ENOSPC`,
        );

        fs.writeFile = writeFile;
        expect(fs.readFileSync(`/output/${GENERATION_MANIFEST}`)).toBe(
          manifest,
        );
        expect(
          fs.fileExistsSync(`/output/${GENERATION_MANIFEST}.partial`),
        ).toBe(false);
        const next = OutputStore.open(target, '/output');
        next.claim('other/types.ts').addStatements('export type C = 3;');
        next.forgetStale();
        await next.commit();
        expect(
          Object.keys(
            JSON.parse(fs.readFileSync(`/output/${GENERATION_MANIFEST}`)).files,
          ),
        ).toEqual(['other/types.ts']);
      },
    );

    it('writes nothing when interrupted before it starts', async () => {
      const target = project();
      const store = OutputStore.open(target, '/output');
      store.claim('models/types.ts').addStatements('export type A = 1;');
      const interruption = new AbortController();
      interruption.abort();

      await expect(store.commit(interruption.signal)).rejects.toBe(
        interruption.signal.reason,
      );

      expect(target.getFileSystem().directoryExistsSync('/output')).toBe(false);
    });
  });

  describe('open', () => {
    it('takes the files of the last run into the same project out of it', async () => {
      const target = project();
      const last = OutputStore.open(target, '/drafts');
      last.claim('draft.ts').addStatements('export type Draft = 1;');

      OutputStore.open(target, '/output', last);

      expect(target.getSourceFile('/drafts/draft.ts')).toBeUndefined();
    });

    /** Opens an output directory whose manifest holds the given text. */
    function openWith(text: string) {
      const target = project();
      target
        .getFileSystem()
        .writeFileSync(`/output/${GENERATION_MANIFEST}`, text);
      try {
        OutputStore.open(target, '/output');
      } catch (error) {
        return error;
      }
      throw new Error('The manifest was accepted');
    }

    it('fails with an output error saying how to resolve a manifest that is not JSON, such as a merge conflict', () => {
      const error = openWith(
        [
          '<<<<<<< HEAD',
          '{ "version": 1, "files": { "a.ts": "…" } }',
          '=======',
          '{ "version": 1, "files": { "b.ts": "…" } }',
          '>>>>>>> feature',
        ].join('\n'),
      );

      expect(error).toBeInstanceOf(GeneratorError);
      expect((error as GeneratorError).kind).toBe('output');
      expect((error as GeneratorError).cause).toBeInstanceOf(SyntaxError);
      const { message } = error as GeneratorError;
      expect(message).toMatch(
        `Cannot parse the generation manifest /output/${GENERATION_MANIFEST}: `,
      );
      expect(
        message.endsWith(
          '. Resolve the merge conflict in it if it has one, or delete it; without it this run cannot remove the stale files of the last run.',
        ),
      ).toBe(true);
    });

    it('fails with an output error asking for an upgrade on a manifest a newer generator wrote', () => {
      const error = openWith('{"version":2,"files":{},"owners":{}}');

      expect(error).toBeInstanceOf(GeneratorError);
      expect((error as GeneratorError).kind).toBe('output');
      expect((error as GeneratorError).message).toBe(
        `The generation manifest /output/${GENERATION_MANIFEST} was written by a newer wow-generator (manifest version 2); this one reads version ${MANIFEST_VERSION}. Upgrade wow-generator.`,
      );
    });

    it.each([
      ['no version', '{"files":{}}'],
      ['an older version', '{"version":0,"files":{}}'],
      ['a version that is not a number', '{"version":"2","files":{}}'],
      ['a fractional version', '{"version":1.5,"files":{}}'],
      ['no files', '{"version":1}'],
      ['files as an array', '{"version":1,"files":[]}'],
      ['pending as an array', '{"version":1,"files":{},"pending":[]}'],
      ['pending as null', '{"version":1,"files":{},"pending":null}'],
      ['JSON that is not an object', 'null'],
    ])('fails with an output error on a manifest with %s', (_, text) => {
      const error = openWith(text);

      expect(error).toBeInstanceOf(GeneratorError);
      expect((error as GeneratorError).kind).toBe('output');
      expect((error as GeneratorError).message).toBe(
        `Invalid generation manifest /output/${GENERATION_MANIFEST}: expected "version": 1, a "files" object and, when present, a "pending" object. Restore it from version control, or delete it; without it this run cannot remove the stale files of the last run.`,
      );
    });

    it.each([
      ['a hash that is not a list', '"a.ts":"0"'],
      ['an empty list', '"a.ts":[]'],
      ['a hash that is not SHA-256', '"a.ts":["0"]'],
      ['a path that is not TypeScript', `"a.js":["${'0'.repeat(64)}"]`],
    ])('fails with an output error on a pending entry with %s', (_, entry) => {
      const error = openWith(`{"version":1,"files":{},"pending":{${entry}}}`);

      expect(error).toBeInstanceOf(GeneratorError);
      expect((error as GeneratorError).kind).toBe('output');
      expect((error as GeneratorError).message).toMatch(
        /^Invalid generated file entry in \/output\/\.wow-generator\.json: a\./,
      );
    });

    it('rejects a pending path outside the output directory', () => {
      const error = openWith(
        `{"version":1,"files":{},"pending":{"../outside.ts":["${'0'.repeat(64)}"]}}`,
      );

      expect(error).toBeInstanceOf(GeneratorError);
      expect((error as GeneratorError).message).toMatch(
        'outside the output directory',
      );
    });
  });
});
