/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 */
import { pathToFileURL } from 'node:url';
import { cli } from './nightly-issues.mjs';
import { LOWERED, review } from './pr-rules.mjs';
import { readProjectVersion } from './project-version.mjs';
import { isAnswered, isFix, PATROL } from './release-admission.mjs';

// Opens the patrol's issue when one is due, with the pull requests it has to
// read (.github/RULES.md). Which paths hold a check or a limit, and which
// review a change asks for, only pr-rules.mjs says. The issue names pull
// requests by number alone: their titles are text that others wrote. Its table
// says what came of the changes since the last patrol, under the rows of the
// patrols before.
//
//   [GH_REPO=<owner/repo>] node .github/scripts/patrol.mjs [--dry-run]
//
// nightly-issues.yml runs it after each sweep. `--dry-run` prints the issue,
// due or not, and opens none.

/**
 * What came of the changes, by which the rules are judged. The first row is
 * the three days before the constitution (#10305), counted by this script;
 * until #10362 no body said whether somebody else had read the change.
 */
export const RESULTS = {
  heading: 'What came of it',
  head: [
    '| Merged since | Changes of code | Read by somebody else | Findings of medium or above in each of those | Pushed again after opening | CI ended red or was run again | Published main code grew by | Pages grew by |',
    '|---|---|---|---|---|---|---|---|',
  ],
  first: '| 2026-12-19 | 209 | - | - | 66% | 32% | +22,642 | -1,075 |',
};

/** The rules, and the part of a Skill that says what to do; its references follow the code. */
const RULE =
  /(^|\/)(AGENTS|CONTRIBUTING|RELEASING|RULES|SKILL)\.md$|^documentation\/designs\/(constitution|principles|exceptions)\.md$/;

/** Limits, the scripts and the workflows and builds that hold them, and the lists of exceptions from a check. */
const LIMIT =
  /^test\/(architecture|mutations)\/|^(config|build-logic|\.github\/(workflows|actions))\/|\.gradle\.kts$|^renovate\.json$|^codecov\.yml$|^(\.github\/|typescript\/[^/]+\/)?scripts\/(?!test_)(?!.*\.test\.)|\/vitest\.config\.ts$|(?:^|\/)eslint\.config\.m?[jt]s$|^documentation\/designs\/exceptions\.md$|(ratchet|budget|allow(ed|list)|exceptions?)[^/]*\.(json|ya?ml|txt)$/i;

/** The titles of the issues by which what is wrong with a rule comes up. */
export const RAISED = ['Rule: ', '[Decision] ', '[Skill] '];

/** How each question of a patrol is answered, in the order of PATROL.questions. */
const answering = (before, since) => [
  'Say why the rule or the Skill failed: missing, wrong, not worth its cost, never read, or read and broken. Each asks for another repair. When nobody raised a `Rule: ` issue since the last patrol, ask the owner what had to be said twice.',
  'Run the search that was written down for each.',
  'Count the fixes and the reviews below by kind. Open a `Rule: <kind>` issue for each of the two, with the search that finds it. What a text scan can hold, and what concerns stored formats, isolation, permissions or contracts of several backends, has had its check the first time.',
  `Look at the two patrols before this one${before.map(({ number }) => ` #${number}`).join('') || ' (there is none yet)'}: what each change listed there promised, and whether the table shows it; for a Skill, its evals and the \`[Skill]\` issues. For a rule that went: did its mistake come back?`,
  `What users report: \`gh issue list --state all --search 'created:>=${since} -author:Ahoo-Wang -author:app/github-actions'\`. The copies of the real services on \`main\`, never their own checkouts, their tests with the outside network closed: built, failed, or not measured (ask the owner for access before you write that), and how much of their code is not business. If our own main code or pages grew: by what, and what can go?`,
  'Was each level below right, and does the largest `deep` have its report? Was a limit loosened, and why? Is a decision missing?',
];

/** A change of code, by its title: what the results are counted over. */
export const isCode = title =>
  isFix(title) || /^(?:feat|perf|refactor)(?:\([^)]*\))?!?:/.test(title);

/**
 * The row of these changes in the table of results: of the changes of code, but
 * for the lines, which are the net of all but a dependency bot's that ask for no
 * review. `runs` are the runs of ci.yml for pull requests, each
 * `[branch, commit, conclusion, attempt]`. GitHub keeps the conclusion of the
 * last attempt alone, so a second attempt stands for a failure; a job that
 * failed in a run which the next push then cancelled is not seen.
 */
export function results(since, changes, runs) {
  const lines = of => {
    const sum = changes.reduce((all, change) => all + change[of], 0);
    return sum.toLocaleString('en', { signDisplay: 'exceptZero' });
  };
  const code = changes.filter(({ title }) => isCode(title));
  const read = code.filter(({ findings }) => findings !== undefined);
  const heads = new Map(
    code.map(({ headRefName }) => [headRefName, new Map()]),
  );
  for (const [branch, commit, conclusion, attempt] of runs) {
    const commits = heads.get(branch);
    commits?.set(
      commit,
      commits.get(commit) || RED.has(conclusion) || Number(attempt) > 1,
    );
  }
  const seen = [...heads.values()].filter(({ size }) => size);
  const share = (some, all) =>
    all.length ? `${Math.round((100 * some.length) / all.length)}%` : '-';
  return `| ${[
    since.slice(0, 10),
    code.length,
    share(read, code),
    read.length
      ? (
          read.reduce((sum, { findings }) => sum + findings, 0) / read.length
        ).toFixed(2)
      : '-',
    share(
      seen.filter(({ size }) => size > 1),
      seen,
    ),
    share(
      seen.filter(commits => [...commits.values()].includes(true)),
      seen,
    ),
    lines('grown'),
    lines('pages'),
  ].join(' | ')} |`;
}

/** A line that lowers the review, as pr-rules.mjs takes it. */
const MOVED = new RegExp(`Review:\\W*none,? (${LOWERED.join('|')})`, 'i');

/** How a run ends that somebody has to look at; one that was cancelled made way for the next push. */
const RED = new Set(['failure', 'timed_out', 'startup_failure']);

/** The rows of the table in the body of a patrol's issue. */
const rowsOf = body =>
  body
    ?.split(`## ${RESULTS.heading}`)[1]
    ?.split('\n## ')[0]
    .match(/^\| \d{4}-\d\d-\d\d \|.*\|$/gm);

export function patrol({
  gh = cli,
  now = Date.now(),
  version = readProjectVersion(),
  dryRun = false,
  log = console.log,
} = {}) {
  const { label } = PATROL;
  const ask = command => JSON.parse(gh(...command.split(' ')));

  // Any other issue with the label is somebody's mistake, and holds up none.
  const patrols = ask(
    `issue list --label ${label} --state all --limit 1000 --json number,title,state,stateReason,createdAt,closedAt,body`,
  ).filter(({ title }) => title.startsWith(PATROL.title));
  const open = patrols.find(({ state }) => state === 'OPEN');
  const done = patrols
    .filter(issue => issue.stateReason === 'COMPLETED' && isAnswered(issue))
    .sort((a, b) => a.closedAt.localeCompare(b.closedAt));
  const last = done.at(-1);
  // Due after the last one was done; what merged meanwhile is not lost.
  const since = last?.createdAt ?? PATROL.since;
  const days = Math.floor(
    (now - Date.parse(last?.closedAt ?? PATROL.since)) / (24 * 3_600_000),
  );
  log(open ? `#${open.number} is open` : `${days} days since the last`);
  if (!dryRun && (open || days < PATROL.days)) return;

  const merged = `merged:>=${since}`;
  const pulls = ask(
    `pr list --state merged --base main --search ${merged} --limit 1000 ` +
      '--json number,title,body,labels,files,headRefName,isCrossRepository',
  );
  const fixes = pulls.filter(({ title }) => isFix(title)).length;
  log(`${fixes} fixes since then`);
  if (!dryRun && fixes < PATROL.fixes && days < PATROL.atMost) return;

  const changes = pulls
    .map(pull => {
      const { number, title, body, labels, headRefName, files: some } = pull;
      // pr-rules.mjs knows a dependency bot so; a fork may give its own branch
      // the same name.
      const bot =
        !pull.isCrossRepository && /^(renovate|dependabot)\//.test(headRefName);
      // That list stops at 100 files, and does not say where one came from,
      // which a line such as "only a move" is judged by, nor what changed in
      // it, which tells a bot's pins.
      const files =
        !bot &&
        some.length < 100 &&
        !MOVED.test(body.replace(/<!--[\s\S]*?-->/g, ''))
          ? some.map(file => ({ ...file, filename: file.path }))
          : ask(
              `api --paginate --slurp repos/{owner}/{repo}/pulls/${number}/files?per_page=100`,
            ).flat();
      return {
        number,
        title,
        headRefName,
        bot,
        ...review({ files, body, bot }, version),
        pages: files
          .filter(file => /(?<!\.api)\.mdx?$/.test(file.filename))
          .reduce((sum, f) => sum + f.additions - f.deletions, 0),
        breaking: labels.some(({ name }) => name === 'breaking-change'),
        touches: pattern => files.some(file => pattern.test(file.filename)),
      };
    })
    // Nobody reviews the pins a dependency bot moves (CONTRIBUTING.md, "Who
    // reviews"); what else its branch changes is read as anyone's.
    .filter(({ bot, level }) => !bot || level !== 'none');
  const raised = [
    `--state open`,
    `--state closed --search closed:>=${since}`,
  ].flatMap(which =>
    ask(`issue list ${which} --limit 1000 --json number,title`).filter(
      ({ title }) => RAISED.some(start => title.startsWith(start)),
    ),
  );
  const list = (heading, found) =>
    `\n## ${heading}\n\n${found.map(({ number, note = '' }) => `- #${number}${note}`).join('\n') || 'None.'}`;
  const largest = ['deep', 'quick', 'none'].flatMap(asked =>
    changes
      .filter(({ level, verdict }) => level === asked && verdict !== 'lowered')
      .sort((a, b) => b.lines - a.lines)
      .slice(0, 1)
      .map(change => ({ ...change, note: `: ${asked}` })),
  );

  // GitHub gives at most 1,000 runs to one question, so each day is asked for.
  const runs = [];
  for (let day = Date.parse(since.slice(0, 10)); day <= now; day += 86_400_000)
    runs.push(
      ...gh(
        'api',
        '--paginate',
        `repos/{owner}/{repo}/actions/workflows/ci.yml/runs?event=pull_request&per_page=100&created=${new Date(day).toISOString().slice(0, 10)}`,
        '--jq',
        '.workflow_runs[] | [.head_branch, .head_sha, .conclusion, .run_attempt] | @tsv',
      )
        .split('\n')
        .filter(Boolean)
        .map(line => line.split('\t')),
    );
  const before = done.map(({ body }) => rowsOf(body)).findLast(Boolean) ?? [
    RESULTS.first,
  ];

  const title = `${PATROL.title}${since.slice(0, 10)}`;
  const body = [
    `${pulls.length} pull requests merged since ${since}, and ${fixes} of them are fixes (GitHub's search gives 1,000 at most). To list the fixes:\n`,
    '```bash',
    `gh pr list --state merged --base main --limit 1000 --search '${merged} fix in:title'`,
    '```\n',
    'What to do with them is in .github/RULES.md. Answer each question in its place here, in this text and not in a comment. What the owner has to decide goes into "Ask the owner" issues, at most three, linked here at the top. Then close this as completed: it is the record, and the next patrol counts from the day this was opened.',
    ...answering(done.slice(-2), since).map(
      (how, n) =>
        `\n## ${PATROL.questions[n]}\n\n${how}\n\n${PATROL.unanswered}`,
    ),
    `\n## ${RESULTS.heading}\n`,
    ...RESULTS.head,
    ...before,
    results(since, changes, runs),
    list(
      'Issues about a rule, a Skill or a decision, open or closed since',
      raised,
    ),
    list(
      'Reviews that found something of medium or above',
      changes.filter(({ findings }) => findings),
    ),
    list(
      'New, changed or deleted rules and Skills',
      changes.filter(({ touches }) => touches(RULE)),
    ),
    list(
      'Lowered review levels',
      changes.filter(({ verdict }) => verdict === 'lowered'),
    ),
    list('The largest that asked for a deep, a quick and no review', largest),
    list(
      'Breaking changes that touched no design page',
      changes.filter(
        ({ breaking, touches }) =>
          breaking && !touches(/^documentation\/designs\//),
      ),
    ),
    list(
      'Changes of CI, a build, a limit or an exception list',
      changes.filter(({ touches }) => touches(LIMIT)),
    ),
  ].join('\n');
  if (dryRun) {
    log(`${title}\n\n${body}`);
    return;
  }
  gh('label', 'create', label, '--force', '--color', '5319e7');
  log(
    gh(
      ...['issue', 'create', '--label', label, '--assignee', 'Ahoo-Wang'],
      ...['--title', title, '--body', body],
    ),
  );
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  patrol({ dryRun: process.argv.includes('--dry-run') });
}
