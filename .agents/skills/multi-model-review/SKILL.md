---
name: multi-model-review
description: >
  Two-reviewer code review of a change (uncommitted changes, a commit range, or a PR):
  dispatch read-only reviewers on two model families (default Claude Fable 5.2 and
  Gemini 4 Neon, or the models the user names), verify every finding in the code,
  fix the valid ones, validate, and report a per-reviewer verdict table. USE THIS for
  "multi-model review", "cross-model review", "ask Fable and Gemini to review this",
  "second opinion from other models", or /multi-model-review. Not for a single-model
  review (use /code-review), and not permission to commit or push.
---

# multi-model-review

Reviewer output is input, not truth. Fix nothing you have not confirmed in the code.

## Rules

- Reviewers are read-only. They may run targeted unit tests, nothing that writes to the tree or
  touches a device. You fix and validate.
- This skill never commits, stages or pushes.
- Mixed worktree: scope the brief and your fixes to the change's files, and name the out-of-scope
  paths to the reviewers.

## Roster

| Reviewer | `providerInstanceId` | `model` | `options` |
|----------|----------------------|---------|-----------|
| Fable | `claudeAgent` | `claude-fable-5-2` | none (default effort) |
| Gemini Neon | `antigravity` | `gemini-4-neon` | `{ "thought_level": "high" }` |

- Models the user names win over this roster. Take each option name from the provider's catalog
  entry. Use the provider's default effort unless the user names one.
- Model ids change. If a requested or default model is missing, say so and ask. Never substitute
  another model or provider.
- From a Claude thread, Fable may run as a native subagent (`model: "fable"`). Use `delegate_task`
  for every other provider.

## Pipeline

1. **Confirm providers, once per thread.** Load `orchestrator_capabilities` and `delegate_task` with
   ToolSearch if deferred. Call `orchestrator_capabilities` with `search` for each model (the short
   list hides some). Each provider needs `canRunChildTask: true`. If one is missing or disabled,
   report and ask.
2. **Scope.** `git status --short`, `git diff --stat` (or the range), and
   `git ls-files --others --exclude-standard` (untracked files are part of the change). Write a
   3-8 line summary of what changed and why, with key paths.
3. **Dispatch both in the same response**, same brief, `role: "review"`, `mode: "async"`,
   `target` from the roster.
   - Keep the default `isolation` (`shared`). A `worktree` drops the uncommitted changes and gives an
     empty diff.
   - PR: if it has a T3 worktree, point the brief there. Otherwise tell reviewers to read
     `gh pr diff <n>` and `gh pr view <n>`. Never check the branch out in the shared checkout.
   - Tell the user in one line that both reviews are running, then end your turn. Completion
     notifications re-invoke you. Do not poll or sleep.
4. **Triage** once both reports arrive (if one fails or times out, say so and use the other). For
   every finding, open the cited code and mark it Valid (the scenario really happens), Invalid, or
   Already handled (cite where), with a one-line reason. Dedupe and note "both" when reviewers
   agree. Fix valid findings inside the change's scope, with JUnit coverage for planning logic. A
   finding that needs a product decision or a large redesign goes to the user, not a guess.
   - Re-review only if the user asks: a new `delegate_task` with the original brief plus findings and
     fixes, never `t3_thread_send` into the old child.
5. **Validate** per `android/AGENTS.md`. Capture Gradle's own exit code (`> "$LOG" 2>&1; echo $?`),
   not a pipe's. If you run `:app:formatKotlin`, it reformats the whole module: revert its changes to
   files outside the change.
6. **Report**: a table per reviewer (or merged with a "Raised by" column):
   `# | Finding (path:line) | Severity | Verdict | Reason`. Then fixes by file (tests included),
   valid findings left unfixed and why, validation run and not run, and that nothing was committed.

## Brief template

Children get no parent history. Use this machine's repo root (`git rev-parse --show-toplevel`); it
differs between the owner's machines, so never copy a path from an older brief.

```text
You are a READ-ONLY code reviewer for the native Android (Kotlin) app in
<absolute repo root> (Gradle wrapper under android/; read AGENTS.md and
android/AGENTS.md first).

READ-ONLY RULES
- Do not edit, create, delete, format, stage, commit, stash, revert, or check
  out anything. Do not run :app:formatKotlin or any task that rewrites sources.
- Do not use adb, an emulator, or any device.
- You MAY run targeted unit tests:
  android/gradlew -p android :app:testInstrumentationUnitTest --tests "<class>"
- Another reviewer may read this checkout at the same time; neither writes.

WHAT CHANGED AND WHY
<3-8 lines: the fix/feature, motivation, key design decisions.>
Key files:
- <path> — <what changed>
Out of scope (ignore): <paths or "none">

HOW TO SEE THE CHANGE
- `git status` and `git diff` <or `git diff <range>`> from the repo root.
- Read untracked files in full (`git ls-files --others --exclude-standard`).
- Read callers and surrounding code, not just the hunks.

WHAT TO LOOK FOR (priority order)
1. Correctness and data loss (library/story JSON, downloaded chapters,
   backups, reading progress).
2. Edge cases: empty/null/legacy values, first run, huge libraries.
3. Cross-feature interactions (sync, downloads, backup/restore, EPUB, TTS,
   reader, archives, tabs).
4. Old persisted JSON and older backups: new fields must read from old data;
   removed fields must not break restore.
5. Concurrency: main-thread I/O, races between engines and UI,
   lifecycle/fold transitions.
6. UI: wrong state, stale rows, folded/unfolded widths.
7. Missed callers, stale docs/AGENTS.md, missing tests for planning logic.
8. Simplifications, last and only if clearly worth it.

REPORT FORMAT
- Most severe first. Each: Severity P1 (crash/data loss) / P2 (broken
  behavior) / P3 (minor); path:line; one-sentence description; concrete
  failure scenario (inputs/state -> wrong result); confidence high/medium/low.
- No praise, padding or diff recap.
- End with "Could not verify": suspicions you could not confirm, tests you
  could not run.
```
