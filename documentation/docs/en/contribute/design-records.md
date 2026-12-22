---
title: Design Records
description: Where Wow's design records live, how the decision ledger is kept, where open work and review findings are tracked, and when a change needs a record of its own.
---

# Design Records

A design record explains why the code is shaped the way it is: the problem, the constraints, the compatibility boundary, the decision and the alternatives rejected. The site says how to use Wow; the records say why it works that way, for the people who change it.

## Wow 10

Wow 10 was redesigned as a whole, and its records live together in [`documentation/designs/`](https://github.com/Ahoo-Wang/Wow/tree/main/documentation/designs), in Chinese:

| Record | Holds |
| --- | --- |
| `README.md` | The index and the conventions |
| `constitution.md` | The goal, the values and the articles, above every other document and the code: read it first |
| `principles.md` | Each sentence of the constitution as a requirement code is judged by, with the test that holds it or the one still missing |
| `exceptions.md` | What does not hold yet, why, and when it ends; the owner approves each |
| `00-architecture.md` | The one-source rule, the overall picture, the hard structural limits and the decisions that span several pages |
| `01`–`08` | One topic each: the programming model, the write path, the log and snapshots, subscriptions and waits, the read side and the contract, modules, migration, the wire formats |
| `09-capability-parity.md` | Where every 9.x capability went |
| `decisions.md` | The decision ledger |
| `YYYY-MM-DD-<topic>-design.md` | A dated record of one decision's design, implementation or review, such as data permissions or contract shapes |

`00` keeps to the picture and to decisions that span several records; detail lives in the topic records, and where they disagree the topic record wins and `00` is fixed in the same change. Each record states its date, baseline and status: draft, adopted, in progress, implemented or superseded.

## The decision ledger

Every Wow 10 decision is recorded once, in `decisions.md`, under a number, `D6` say, that code comments, records and pull requests cite instead of repeating the argument. A decision is **settled** (with its date and who decided), **open** (with a recommendation), **awaiting evidence** (waiting on a spike's result) or **revoked** (naming what replaced it). Work that depends on an assumption awaiting evidence does not start before the evidence is in. When a decision is settled, the ledger is updated first, then the records it affects.

## Open work and review findings

The records say why; they do not track work. Where the work stands and what is open is on GitHub:

- A **milestone** holds the scope of a release: what closes before it, and what follows it. An open issue with no milestone is unscheduled.
- An **issue** holds each review finding and each decided but unscheduled item, one item an issue, with its area and severity labels: its place in the code, what happens and when, and what is left to do. A finding is filed before it is assigned, a fix's pull request names its issue, and the issue is closed when it is dealt with.

The directory therefore keeps no progress page, roadmap or review ledger.

## When a change needs a record

- A decision that spans JVM modules or the repository, or changes a public contract, a wire or storage format, or a module boundary, is recorded: a decision in the ledger, its reasoning in the topic record it belongs to.
- A design for a single TypeScript package or application stays beside it, in its `docs/design/`.
- A plan, review notes or scratch evidence for one change stays out of the repository: the pull request holds it.

[Documentation Governance](./documentation) gives the home of every other kind of document.
