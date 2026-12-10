# The flow model's reports

What this folder holds, since the round pages' flow model moved into the build's `flow` module
([the flow module's plan](../2026-12-04-flow-module.md)):

- **Two generated reports,** written by the module's tool (`sbt "flow/runMain flow.FlowTool render"`), not by hand:
  [round-pages.md](round-pages.md), today's round pages, and [round-pages.variant-d.md](round-pages.variant-d.md),
  design D. Their models are `flow/src/main/scala/flow/models/AsBuilt.scala` and `DesignD.scala`. A test of the
  module fails when a report no longer matches its model.
- **Variants A, B and C as the pilot left them,** a record of the comparison in
  [the flow model plan](../2026-12-04-flow-model.md) §10: each a `.toml` model and the `.md` report the pilot's
  script wrote from it. Nothing reads them any more.

The pilot's script (`flow.py`) and its models of today's pages and of design D are gone with the move; the commit of
the plans' PR has them.
