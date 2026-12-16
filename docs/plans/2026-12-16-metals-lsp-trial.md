# Code intelligence for agents: a Metals language server trial (recorded for later)

**Status:** research done (2026-12-16); plan recorded, not scheduled. The maintainer decided to keep
it and plan it later; nothing is installed and no decision below is taken.
Related: [workflow](../workflow/practices.md) §4.2 (the sbt lock), [dependencies](../dependencies/practices.md)
(pinned tools).

## Why

Agents edit Scala with text tools (grep, sed, Edit) and learn about a broken import or a missed
qualified name only from an sbt compile under the lock. A package move of about 100 specs spends
most of its time waiting for the lock and running tests, not editing; a language server would cut
the compile-and-fix rounds, and with them some sbt runs.

## Options

| | What it gives | Limits |
|---|---|---|
| **Claude Code's LSP tool with Metals** (a code intelligence plugin) | read-only navigation: definition, references, hover, symbols in a file or the workspace, implementations, call hierarchy; the server's errors and warnings after every edit, without an sbt run | no rename or code actions (the tool is read-only); no official Scala plugin (feature request anthropics/claude-code#45132, open); configured only through a plugin's `.lsp.json` (`command`, `extensionToLanguage`, `requestTimeout`, …); worktree behaviour, start-up time and memory for Metals are not documented |
| **Metals MCP** (`metals-mcp --workspace <dir> --transport stdio`, Metals 1.6.6+) | `compile-file`, `compile-module`, `test`, `get-usages`, `inspect`, `typed-glob-search`, Scalafix rules, `format-file` | no rename or definition tools; one user measured 6.7–7.5 s per call through Claude Code's MCP client (unverified) |
| **IntelliJ's MCP server** (already connected to one IDE project) | `rename_refactoring` through the IDE's resolution, symbol search, call analysis, file problems | only the project open in the IDE, not other copies of the repository; one IDE for several agents |
| **Scalafix** (`sbt-scalafix`, SemanticDB) | compiler-checked rewrites by symbol, repeatable in sbt and CI | rules to write; for rewrites done more than once |

Metals runs its own build server JVM per workspace, outside the sbt lock: with several builders'
worktrees that is several GB the lock does not count.

## The trial, when scheduled

1. A small in-repo plugin with Metals' `.lsp.json` (Metals pinned, installed with coursier; a long
   `requestTimeout` for indexing), enabled in one worktree; check how it is wired into project
   settings.
2. Measure Metals there: start-up and indexing time, memory, CPU, and its build server beside the
   lock.
3. The same tasks with and without it: a move of about 10 specs, a helper renamed in about 50
   files, one shared fixture adopted across 5 specs, every caller of a method found. For each:
   tokens, tool calls, wall time, sbt compile runs, compile-and-fix rounds, first-compile success,
   the same suites and counts after.
4. Decide from that: the plugin for every builder or not, how the lock counts Metals (a slot, a
   memory budget, or Metals only where an agent edits Scala), and whether Scalafix is added for
   bulk rewrites.

Decisions it will need: the Metals version, the memory budget per worktree, on by default for
builders or not.

## Sources

Claude Code: [code intelligence plugins](https://code.claude.com/docs/en/plugins/code-intelligence.md),
[the LSP tool](https://code.claude.com/docs/en/tools-reference.md#lsp-tool-behavior),
[plugin LSP servers](https://code.claude.com/docs/en/plugins/components.md#lsp-servers),
[manifest: lspServers](https://code.claude.com/docs/en/plugins/manifest-reference.md#lspservers),
[feature request #45132](https://github.com/anthropics/claude-code/issues/45132).
Metals: [MCP](https://scalameta.org/metals/docs/features/mcp/),
[v1.6.6 (standalone metals-mcp)](https://scalameta.org/metals/blog/2026/03/03/osmium/),
[v1.6.7 (stdio)](https://scalameta.org/metals/blog/2026/04/07/osmium/).
