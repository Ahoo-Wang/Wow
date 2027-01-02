# How the rules correct themselves

For the patrol, and for whoever changes a rule file, a Skill or a check. How any change gets in is in [CONTRIBUTING.md](../CONTRIBUTING.md).

A mistake made once must not come back because nobody remembered it, and a rule that is wrong, or does nothing, is changed or deleted. New kinds of mistakes are found only by reading the code through and by simulation, so silence proves nothing.

| Loop | Starts | Finds | Corrects | How its own stop is seen |
|---|---|---|---|---|
| Every pull request | opened, pushed or its body edited | CI and PR Safety | the session that wrote it | without a result of the required checks nothing merges |
| Nightly | a schedule | the nightly workflows; one that should have run and did not counts as failed; so does a test that passed only on a re-run of the same commit, or was red on `main`: one issue a test, but by day none for what `main` has passed since | an issue opens by itself; green closes it only when it names a cause or a pull request, and red opens it again | `main` moved and no nightly finished for two days: no `x.Y.0` |
| Patrol | 7 days and 100 merged fixes, or 28 days, after the last; a script opens its issue | the script lists; a session sorts by kind, with numbers | at most two `Rule:` issues to correct first, each closed when its check is merged or, if the rule was wrong, its change | overdue by 7 days: no `x.Y.0` and no candidate |
| A rule met at work | somebody finds one, or a Skill, wrong, missing or useless, or a kind of mistake no check holds | whoever meets it | that session, with proof; else a `Rule:` issue for the patrol; what only the owner settles, an "Ask the owner" issue, open until the answer is carried out | the patrol, when it finds none, asks the owner what had to be said twice |
| Read-through | an `x.Y.0` is due | rounds of sessions that did not write the code, as below | ordinary issues | no record: no `x.Y.0` |

What an `x.Y.0` needs is in [RELEASING.md](../RELEASING.md#what-a-version-must-have-passed).

**Where a check goes**, so that people and all three tools (Claude Code, Codex, Antigravity) meet it:
- what must hold: CI;
- what CI would refuse only ten-odd minutes later: the pre-push script;
- what git cannot see: each tool's own hook, all calling one script. A hook may be untrusted or not run, so it only reminds;
- a long, rare procedure: a Skill in `.agents/skills/`, linked from `.claude/skills/`. What must be done every time is not a Skill, because a Skill may go unread.

**The patrol** builds the temporary copies of the real services with `main`, where it can reach them, and answers the questions in its issue. The script writes them, with lists and a table of what came of the changes. An issue closed with a question unanswered does not count.

**A rule or a Skill stays for what it does.** One that guards against a defect is judged by putting the defect back, however rare that is. One meant to make work better says in its pull request how that will show: which column of the table moves, which way and how far, or how the same tasks came out with it and without it, judged by one who does not know which is which. When nothing shows after two patrols, it is changed once, then deleted. A number says where to look, not why.

**What counts as corrected.** A type, a default, a scan of the whole repository or a table run against every backend holds it. A sentence does not, nor a test of only the place that failed. A rule that is written down and still broken becomes a check, not a louder sentence, or is deleted with the evidence. Stored formats, isolation, permissions, contracts of several backends and whatever a text scan can hold get theirs the first time; of the rest, the patrol picks two.

**The read-through.** A round reads the whole repository once, at one commit, shared among sessions: documents, workflows and deployment files too. Its readers are told nothing that was found before; they open no issue, and look at none and at no pull request. Whoever keeps the record compares afterwards and writes for each round its commit, how many defects it found of each severity, which share it found by itself of those that stood open when it began, and what it left unread. A round that left a part unread, or found less than half of those, does not count. It is over after two rounds in a row that count and find nothing new of high severity or above; a new one of that severity, in any round, is mended and starts the count again.

**What converging means.** The number of open issues says how hard somebody looked, not how much is wrong: leaving a review out keeps it low and mends nothing. What counts is what such a round still finds, by severity, and that a kind of mistake that was mended at its root is not found again.

**At its root.** A rule that is broken again after two merged fixes gets one home, at the latest, before its places are mended: one function, a type whose use the compiler enforces, or one table of cases that every place runs. A second finding of the same kind against one mechanism also reopens whether "not supported" suffices instead of adding another branch. What loses data or crosses access is mended at once, and gets its home after. Then somebody who did not build it looks for what escapes it.

**Judging engineering standards.** The four standards in [AGENTS.md](../AGENTS.md#how-we-work) (first-principles root-cause design, high cohesion / low coupling with clear boundaries, external benchmarking, and verifying & reusing mature wheels before building) are reviewed on design and fix pull requests—and Standard #4's reuse check on tooling pull requests as well—(excluding pure moves and dependency updates) against the four statements in `AGENTS.md`: (1) which convention-following user hits the case, (2) what code or complexity was removed, (3) which existing dependency, toolchain or mature open-source option was checked and tested for reuse before writing custom machinery (or why none fit; checked on tooling pull requests too) and, for non-trivial design trade-offs, which mature open-source implementation was inspected and what was learned, and (4) if commit-path cost is added, which benchmark exercises it. Across two patrols, they are judged by `Published main code grew by` in the patrol table and check/test maintenance (checking whether net growth per change shrinks—especially on fix pull requests—and bespoke non-domain infrastructure, parser, codec and check code shrinks or is deleted) and by repeated fix kinds counted in patrol question 3 (fewer recurring defect kinds and fewer edge-case fix rounds against custom mechanisms); per the rule above, any standard that shows no effect after two patrols is changed once (or promoted into an automated check) and then deleted.

**Deleting.** That a check never fired is no reason to delete it: put back the defect it guards against. If it turns red, keep it; if not, repair it. A false alarm is a defect, so a new check brings cases it must let through, taken from an existing list. Once a check holds a rule, the text goes and the check's name stays.

**Keeping the ruler honest.** Tighten freely. Loosening says why in its pull request, and the patrol reads each; what the owner alone may loosen is in [AGENTS.md](../AGENTS.md#ask-the-owner-first).
