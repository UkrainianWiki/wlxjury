---
name: writing-guidelines
description: Review docs/prose for Writing Guidelines compliance. Use when asked to "review my docs", "check writing style", "audit prose", "review docs voice and tone", or "check this page against the writing handbook".
metadata:
  author: vercel
  version: "1.0.0"
  argument-hint: <file-or-pattern>
---

# Writing Guidelines

> **Project copy (WLX Jury Tool).** This is `skills/writing-guidelines/SKILL.md` of
> [vercel-labs/agent-skills](https://github.com/vercel-labs/agent-skills) (commit
> 5a37a6329fbad3666c3207392a6a7c0110e92efb), MIT (see NOTICE), with its rules,
> `command.md` of [vercel-labs/writing-guidelines](https://github.com/vercel-labs/writing-guidelines)
> (commit 83e2316b034cf572400513538e4e4da01c4cc742, MIT), copied next to it as `rules.md`. Two
> changes: the rules are read from that pinned copy, never fetched from `main`, and the project
> note below says which rules apply here. The same files are in `.claude/skills/` and
> `.agents/skills/`; change both together and update deliberately (docs/README.md §5, "Writing
> guidelines").
>
> **Which rules apply.** The rules are Vercel's docs handbook. For this project's user guide
> (`docs/user/`) and its texts in the tool (`conf/messages.en`), apply: voice and tone, banned
> words, concision, AI-generated tells, headings (sentence case, descriptive), structure
> (opening summary, acronyms, short paragraphs), lists, emphasis, ellipsis, units, links'
> anchor text, and "no dashes as punctuation". Leave out, as Vercel's own or against this
> project's conventions (docs/README.md §4, §5): page plans and `meta.*` fields, content types
> as front matter, `<Steps/>`, TypeScript and model strings, Vercel links, pricing, the ACME
> account, the AI workflow and review process (docs/workflow/practices.md governs), curly quotes
> (the guide and the messages use straight ones), and hard-wrapped paragraphs (the docs wrap at
> about 100 columns). Bold stays for labels of the tool (`**Distribute to jurors**`), the
> labelled role notes (`**Admins:**`) and the label at the start of a help link's paragraph,
> which `HelpLinksSpec` requires. A finding is a proposal: the maintainer decides, and a fix
> keeps the page's `<a id>` anchors and the tool's labels as `messages.en` has them.

Review files for compliance with Writing Guidelines.

## How It Works

1. Read the guidelines from `rules.md` in this skill's folder
2. Read the specified files (or prompt user for files/pattern)
3. Check against the rules that apply (the project note above)
4. Output findings in the terse `file:line` format

## Guidelines Source

The rules are `rules.md` next to this file: a pinned copy of

```
https://raw.githubusercontent.com/vercel-labs/writing-guidelines/83e2316b034cf572400513538e4e4da01c4cc742/command.md
```

Never fetch the rules from `main`: an update is a deliberate change of `rules.md` (the project
note above).

## Usage

When a user provides a file or pattern argument:
1. Read the guidelines from `rules.md`
2. Read the specified files
3. Apply the rules that apply (the project note above)
4. Output findings using the format specified in the guidelines

If no files specified, ask the user which files to review.
