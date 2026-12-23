/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { blocks } from './docs-samples.mjs';

// Nobody changes Wow's data around Wow: every guarantee rests on it (the
// constitution, "前提"). So no page, and no message the code prints, gives
// anybody a statement that writes to a table or a collection of Wow's, but
// those ALLOWED lists by place and reason. docs-consistency.mjs runs it.
//
// - In Markdown (the evals of the Skills aside), and in the texts of the
//   consoles and the deployment files: an SQL or a mongosh write that names
//   such a table, and a mongosh write that names no collection at all.
// - In the strings of the main Kotlin code that are prose: the same, and the
//   words that tell the reader to write ("insert its record", "delete them").
//
// Not looked for: what changes a schema and no row (`CREATE`, `ALTER TABLE …
// ADD COLUMN`, an index), a `GRANT`, a read, the SQL a store runs itself, and
// what a page says in words alone, where a pattern is wrong more often than
// right: a review reads that.

const KAFKA = ['en', 'zh'].map(
  locale => `documentation/docs/${locale}/operate/kafka.md`,
);
const BACKUP = ['en', 'zh'].map(
  locale => `documentation/docs/${locale}/operate/backup.md`,
);
const CLICKHOUSE = ['en', 'zh'].map(
  locale => `documentation/docs/${locale}/operate/clickhouse.md`,
);

/** The fourth entry of documentation/designs/exceptions.md: these go with it. */
export const READ_POSITION =
  'moves or drops a read position where a processor stops with no other way on: the fourth exception, until 10.1.0 (#8879)';

/** Every write that may stand, word for word, by the places that give it. One that a place no longer gives is a problem too. */
export const ALLOWED = [
  {
    places: KAFKA,
    why: READ_POSITION,
    writes: [
      // Checkpoints that name no topic id: adopted, or deleted.
      `UPDATE wow_checkpoint SET incarnation = '<topic id>' WHERE service = '<service>' AND lease_group = 'topic:<topic>' AND incarnation = ''`,
      `db.wow_checkpoint.updateMany({ service: "<service>", lease_group: "topic:<topic>", incarnation: "" }, { $set: { incarnation: "<topic id>" } })`,
      `DELETE FROM wow_checkpoint WHERE service = '<service>' AND lease_group = 'topic:<topic>' AND incarnation = ''`,
      `db.wow_checkpoint.deleteMany({ service: "<service>", lease_group: "topic:<topic>", incarnation: "" })`,
      // A leader epoch that went back.
      `DELETE FROM wow_checkpoint WHERE service = '<service>' AND lease_group = 'topic:<topic>' AND incarnation = '<topic id>' AND subscription = '<subscription>' AND partition = <partition>`,
      `db.wow_checkpoint.deleteMany({ service: "<service>", lease_group: "topic:<topic>", incarnation: "<topic id>", subscription: "<subscription>", partition: <partition> })`,
    ],
  },
  {
    places: BACKUP,
    why: READ_POSITION,
    writes: [
      // A log restored behind its checkpoints.
      `DELETE FROM wow_checkpoint WHERE service = '<service>' AND lease_group = '<group>' AND incarnation = '' AND subscription = '<subscription>' AND partition = <partition>`,
      `db.wow_checkpoint.deleteMany({ service: "<service>", lease_group: "<group>", incarnation: "", subscription: "<subscription>", partition: <partition> })`,
    ],
  },
  {
    places: [
      'core/runtime/src/main/kotlin/me/ahoo/wow/runtime/source/TopicIncarnations.kt',
    ],
    why: READ_POSITION,
    writes: ['adopt them', 'delete them'],
  },
  {
    places: [
      'core/runtime/src/main/kotlin/me/ahoo/wow/runtime/subscription/WorkerStarts.kt',
    ],
    why: READ_POSITION,
    writes: ['reset the checkpoints'],
  },
  {
    places: CLICKHOUSE,
    why: 'moves the schema of a catalog a pre-release created: ClickHouse changes no key in place, and the rows are copied as they are, none changed',
    writes: [
      'INSERT INTO <db>.wow_catalog_new (<columns>) SELECT <columns> FROM <db>.wow_catalog SETTINGS insert_allow_materialized_columns = 1',
      'EXCHANGE TABLES <db>.wow_catalog AND <db>.wow_catalog_new',
    ],
  },
];

const QUOTE = '["\'`]?';
/** A table of Wow's as a statement names it: `wow_…`, a ClickHouse sink's `<ctx>__<agg>__state`, or a name the code fills in. */
const TABLE = `(?:${QUOTE}[\\w<>-]+${QUOTE}\\.)?${QUOTE}(?:wow_|[\\w<>-]+__(?:state|events|state_events)(?:_local)?\\b|\\$)`;
const SHELL_WRITE =
  'insertOne|insertMany|updateOne|updateMany|replaceOne|deleteOne|deleteMany|bulkWrite|findOneAnd\\w+|findAndModify';

/** What writes rows to a table of Wow's, or takes them away. */
const STATEMENTS = [
  // With what follows the name: "who may insert into wow_catalog" is a grant.
  `\\b(?:INSERT|REPLACE)\\s+INTO\\s+${TABLE}[^\\s(]*\\s*(?:\\(|(?:VALUES|SELECT|SET|DEFAULT|FORMAT)\\b)`,
  `\\b(?:MERGE\\s+INTO|DELETE\\s+FROM|TRUNCATE(?:\\s+TABLE)?|DROP\\s+TABLE(?:\\s+IF\\s+EXISTS)?|RENAME\\s+TABLE|EXCHANGE\\s+TABLES)\\s+${TABLE}`,
  `\\bUPDATE\\s+${TABLE}\\S*\\s+SET\\b`,
  `\\bCOPY\\s+${TABLE}[^;]*?\\sFROM\\b`,
  // ClickHouse's mutations.
  `\\bALTER\\s+TABLE\\s+${TABLE}[^;]*?\\s(?:DELETE|UPDATE)\\s`,
  `(?:\\bdb\\.|[[(]\\s*["'\`])(?:wow_|\\$)[\\w<>-]*["'\`]?\\s*[\\])]?\\s*\\.\\s*(?:${SHELL_WRITE}|insert|update|remove|drop|renameCollection)\\s*\\(`,
  // No collection named: nothing tells it from one of Wow's.
  `(?<![\\w.])(?:${SHELL_WRITE})\\s*\\(\\s*[{[]`,
  `\\b(?:insert|update|delete|findAndModify|drop)\\s*:\\s*["'\`]wow_`,
  // An index that expires rows.
  `\\b(?:wow_|claimed_at)[^;]*?\\bexpireAfterSeconds\\b`,
];
const IN_CODE = STATEMENTS.map(pattern => new RegExp(pattern, 'i'));
/** Among words the SQL is in capitals: "who may insert into wow_catalog (the sinks)" is a sentence. */
const AMONG_WORDS = STATEMENTS.map(pattern => new RegExp(pattern));

const ROW =
  '(?:placeholder|checkpoint|claim|record|row|document|counter)(?:s|\\(s\\))?(?!\\w)';
/** The words of a message that tell its reader to write. */
const TOLD = new RegExp(
  `\\b(?:(?:insert|delete|adopt)\\s+them\\b` +
    `|insert\\s+(?:\\{[^}]*\\}|\\$[\\w.{}]+\\s+into\\b)` +
    `|(?:insert|delete|remove|reset|edit|trim)\\s+(?:the|its|their|this|that|those|any|old|stale)\\s+(?:[\\w-]+\\s+){0,2}?${ROW}` +
    `|restore\\s+(?:the|its|their)\\s+${ROW}\\s+in\\b)`,
  'gi',
);

const plain = text => text.replace(/\s+/g, ' ').trim();
const lineAt = (text, index) => text.slice(0, index).split('\n').length;

/** `[{ line, write }]`: the statements of a Markdown page that write to a table of Wow's. */
export function writesOnPage(text) {
  const found = [];
  const take = (line, write, statements = IN_CODE) => {
    if (statements.some(statement => statement.test(write)))
      found.push({ line, write: plain(write) });
  };
  const lines = text.split('\n');
  for (const { line, body } of blocks(text)) {
    const height = body ? body.split('\n').length : 0;
    lines.fill('', line - 1, line + height + 1);
    // A statement ends at a semicolon or a blank line.
    for (const { 0: code, index } of body.matchAll(/(?:(?!\n\s*\n)[^;])+/g))
      take(line + lineAt(body, index + code.search(/\S|$/)), code);
  }
  lines.forEach((words, index) => {
    // What stands in backticks is a statement of its own; the rest is read without it.
    const rest = words.replace(/(`+)(.*?)\1/g, (span, ticks, code) => {
      take(index + 1, code);
      return ' ';
    });
    take(index + 1, rest, AMONG_WORDS);
  });
  return found.sort((a, b) => a.line - b.line);
}

/**
 * The strings of a Kotlin source, `[{ line, text }]`: literals joined by `+`
 * are one, and what a template holds stands in it as it is written.
 */
export function kotlinStrings(source) {
  const found = [];
  let open;
  const literal = start => {
    const raw = source.startsWith('"""', start);
    const quote = raw ? '"""' : '"';
    let at = start + quote.length;
    while (at < source.length && !source.startsWith(quote, at)) {
      if (!raw && source[at] === '\\') at += 2;
      else if (source.startsWith('${', at)) at = code(at + 2, true);
      else at++;
    }
    // A raw string may end in quotes of its own.
    if (raw) while (source[at + 3] === '"') at++;
    return {
      text: source.slice(start + quote.length, at),
      end: at + quote.length,
    };
  };
  /** A comment or a character: neither holds a string. */
  const skip =
    /\/\/[^\n]*|\/\*[\s\S]*?\*\/|'(?:\\u[\da-fA-F]{4}|\\.|[^\\'\n])'/y;
  /** Reads code from `at`: to the end of the source, or past the brace that closes a template. */
  const code = (at, template) => {
    let depth = 0;
    while (at < source.length) {
      skip.lastIndex = at;
      const skipped = skip.exec(source)?.[0];
      if (skipped) {
        if (!template && skipped[0] === "'") open = undefined;
        at += skipped.length;
        continue;
      }
      if (source[at] === '"') {
        const { text, end } = literal(at);
        if (!template) {
          if (!open)
            found.push((open = { line: lineAt(source, at), text: '' }));
          open.text += text;
        }
        at = end;
        continue;
      }
      if (template && source[at] === '{') depth++;
      if (template && source[at] === '}' && depth-- === 0) return at + 1;
      if (!template && !/[\s+]/.test(source[at])) open = undefined;
      at++;
    }
    return at;
  };
  code(0, false);
  return found;
}

/** `[{ line, write }]`: what the messages of a Kotlin source tell their reader to write to a table of Wow's. */
export function writesInMessages(source) {
  return kotlinStrings(source).flatMap(({ line, text }) => {
    const message = plain(text.replaceAll('\\"', '"'));
    // Three words in a row are prose; the SQL a store runs has none.
    if (!/[a-z]+ [a-z]+ [a-z]+/.test(message.replace(/\$\{.*?\}/g, '$')))
      return [];
    const said = [...message.matchAll(TOLD)].map(([words]) => words);
    for (const statement of AMONG_WORDS) {
      const write = statement.exec(message);
      if (write) said.push(write[0]);
    }
    return [...new Set(said.map(plain))].map(write => ({ line, write }));
  });
}

const isPage = path => path.endsWith('.md') && !path.includes('/evals/');
const isMessages = path =>
  /\/src\/main\/.*\.kt$/.test(path) && !path.includes('/evals/');
const isTexts = path =>
  /^(?:deploy|platform|typescript)\/.*\.(?:tsx?|ya?ml|tpl)$/.test(path) &&
  !/\.(?:test|spec)\.|\/(?:tests?|e2e)\//.test(path);

/** The writes `files` give that `allowed` does not list, and the entries of `allowed` that nothing gives any more. */
export function handWriteProblems(files, read, allowed = ALLOWED) {
  const unused = new Set(
    allowed.flatMap(({ places, writes }) =>
      places.flatMap(place => writes.map(write => `${place}: ${write}`)),
    ),
  );
  const listed = new Set(unused);
  const problems = [];
  for (const file of files) {
    const writes = isMessages(file)
      ? writesInMessages(read(file))
      : isPage(file) || isTexts(file)
        ? writesOnPage(read(file))
        : [];
    for (const { line, write } of writes) {
      const entry = `${file}: ${write}`;
      unused.delete(entry);
      if (!listed.has(entry))
        problems.push(
          `${file}:${line}: tells to write to Wow's data by hand: ${write}. Nobody changes it around Wow: say what Wow does itself, which grant it lacks, or to restore a complete backup (docs-hand-writes.mjs)`,
        );
    }
  }
  for (const entry of unused)
    problems.push(`${entry}: is no longer there; take it out of ALLOWED`);
  return problems;
}
