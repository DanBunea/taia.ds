# CLAUDE.md — taia.ds

Polylith library: server-side UI components over Datastar SSE. Published as `io.github.danbunea/taia.ds`.

## Commands

```shell
bb test          # unit tests: Kaocha + RCF inline tests (clojure -M:dev:test)
bb e2e-test      # Playwright suite vs the examples app on :7799 (scripts/e2e.clj; Node >= 18 via nvm); bb e2e-test <spec> [--headed]
bb coverage      # unit tests under Cloverage → target/coverage/index.html; bb coverage <ns-prefix> reports only those nss
bb check         # poly check (workspace validation)
bb info          # poly info
bb dev           # examples app on http://localhost:7788, nREPL on 7789; bb dev <port> (or PORT=) for another, nREPL on the next
bb api-index     # regenerate docs/api.md (run after changing an interface)
bb template-test # generate acme/shop from template/ into target/template-test, run its bb test/check/uberjar + a jar smoke test; bb template-test <taia-version> [--e2e] (--e2e: also its Playwright specs)
bb format        # cljfmt fix   (bb format:check to verify)
bb jar           # build target/taia.ds-<version>.jar from projects/taia-ds (`version` in build.clj)
bb install       # jar + install into ~/.m2
bb deploy        # jar + deploy to Clojars (CLOJARS_USERNAME / CLOJARS_PASSWORD)
```

A release: bump `version` in `build.clj`, pin it in the README and as `:taia-version` in
`template/resources/taia/app/template.edn`, give it a `## <version> — <date>` heading in the
CHANGELOG, commit, tag `v<version>` on that commit and push the tag, then `bb deploy`. `deploy`
refuses to run until all of that agrees (cljdoc reads the README and `docs/` from the tag).

## Layout

- `components/<brick>/` — `deps.edn` (paths only) + `src/taia/ds/<brick>/...`; public API in `taia.ds.<brick>.interface`. Libraries are declared in `projects/taia-ds/deps.edn` and the root `:dev` alias, never in bricks.
- `projects/taia-ds/` — the published library (all three bricks: `datastar`, `logging`, `extensions`; the state machines are the `io.github.danbunea/taia.state-machines` dependency). `workspace.edn` marks `datastar` as `:necessary` there (it is the top of the dependency tree). `projects/examples/` — bricks + the `examples` base; runnable, never published.
- `bases/examples/` — `core.clj` (the reference Ring/reitit/Jetty wiring: async Jetty, both handler arities, `wrap-resource "datastar"` + `wrap-content-type`, a `?user=` stand-in for auth), `components/home/` (the page is itself a component: a GET on `/ds/nds/home.home/home/init?example=…` renders it — there is no page route; `start!` returns that URL), `components/<group>/<name>.clj` + `<name>_controller.clj` (eight examples, one concept each; the two weather ones call Open-Meteo unless `TAIA_EXAMPLES_FAKE_WEATHER` is set, which also makes the live weather refresh every 2 s instead of 30), `test/` (`test_support.clj` drives the pipeline in process; `examples_test.clj` is the executable spec every `docs/examples/*.md` article points at). A new example = component pair + registry entry + article + test block, and it ends its root element with `(inspect/state-pre ctx)` — the state + memory viewer every example shows.
- `development/src/dev.clj` — `bb dev` starts the examples app and an nREPL on 7789 (`bb dev <port>` / `PORT` / `NREPL_PORT` move them; a port in use stops it with a message naming the port, from `on-port`) (Clojure MCP `clojure_eval` with `port 7789` reaches the running server, e.g. `send-ui!`). From any REPL: `(start!)` / `(stop!)` / `(restart!)` (also in `user`, which loads `dev` lazily); they never touch the nREPL.
- `e2e/` — Playwright specs, one per example, all under `tests/helpers/console-guard.ts` (fails on any console error: the only detector of a Datastar attribute-pass abort). `live-counter.spec.ts` and `countdown.spec.ts` use two browser contexts as two users. A new example gets a spec here too.
- `docs/img/component-flow.svg`, `repl-event-flow.svg` and `connected-invoke-flow.svg` — the README animations: a click on the counter through the component flow (browser ↔ in-chan → controller → view → out-chan, the `:invoke` proc drawn idle beside the controller), the connected live counter with two ways in (a one-shot click in a flow of its own on the left, a REPL `send-event!` through the connection's flow on the right; `:invoke` idle too), and a connected weather card whose INIT enters a state with an `:invoke` (the spinner answers the INIT, the `:src` runs in `:invoke`, the landed state comes down the stream). The first two open on a "you write this" frame (only the controller and the view lit). GENERATED: edit `scripts/component_flow_svg.clj` (shared drawing, one scene per animation with its steps timeline, ramon.css colours), then `bb component-flow-gif` regenerates the SVGs and renders the GIFs. Keep the code the first two show in sync with `basics/counter*.clj` and `live/live_counter*.clj`; the weather card is a simplified example 8 (live weather).
- `docs/img/counter-flow.svg` — the one-click animation in `docs/examples/01-counter.md` (SMIL, 13 s loop, timeline in the file's header comment); edit the SVG, then `bb flow-gif` renders `counter-flow.gif` frame by frame through `e2e/render-flow.mjs` (steps the SVG clock, so the GIF is exact). Keep the code it shows in sync with `basics/counter*.clj`.
- `template/` — the deps-new template `taia/app` (`clojure -Tnew create :template io.github.danbunea/taia.ds%template%taia/app :name acme/shop`; `docs/new-project.md`). `template/deps.edn` is `{:paths ["resources"]}`; under `resources/taia/app/`: `template.edn` (`:taia-version` = the README pin, bump it on release; `:port`/`:nrepl-port`), `root/` (copied as is), and `base-src/` `base-test/` `project/` (moved to namespaced paths by `:transform`). Its sources carry `{{top/ns}}`-style placeholders, so it is on no classpath: poly, kaocha and cljfmt never see it — `bb template-test` is its only check (it also rejects unknown `{{…}}` placeholders). The generated app is the examples app cut down to counter + live counter: keep `base-src/` (core, home, counter*, live_counter*, inspect — counter*, live_counter* and inspect are the examples' files, inline tests included, with only the namespace renamed), `base-test/` (test_support + the home/counter/live-counter blocks of `examples_test.clj`), `root/development/src/dev.clj` and `root/e2e/` + `root/scripts/e2e.clj` (console-guard, counter and live-counter specs, the runner) in sync with `bases/examples`, `development/`, `e2e/` and `scripts/e2e.clj`.
- `docs/` — cljdoc articles (`doc/cljdoc.edn` is the tree). `docs/gotchas.md` is the distilled production knowledge: add to it when a bug teaches something about the framework. `docs/api.md` is generated.
- `build.clj` — tools.build; inlines bricks, writes a Maven-only pom, refuses to build if a `poly/*` dep leaks into the pom.

## Conventions

- Keep the bricks application-agnostic: no product CSS, routes, or component names in `components/`. Bases and consumers use `taia.ds.<brick>.interface` only (`poly check` enforces it) — if component code needs a helper from `adapters.*`, expose it on the interface.
- Tests are inline RCF `(tests …)` blocks in `src` (no `deftest`); src dirs are Kaocha test paths. Values bound with `def`, assertions top-level.
- Dynamic requires: component discovery resolves `<search-path>.<component>` and `-controller` siblings at runtime; the default search path is EMPTY — the library ships no components; `discovery_test.clj` defines its fixture in memory under its own prefix.
- `datastar.js` and `dev.data-star.clojure/sdk` versions must match: JS v1.0.5 with SDK 1.0.0-RC13 (the Clojure SDK keeps RC numbering; RC13 targets JS ≥ 1.0.4).
- Brick-local notes: `components/datastar/CLAUDE.md`.

## CodeScene

After changing code, run `code_health_review` on the changed files. If Code Health drops, fix the issues, run the review again, and use `code_health_score` to confirm the result. Before finishing, run `pre_commit_code_health_safeguard` and only stop when it passes. Before a PR, `analyze_change_set` against `main` must pass its quality gate.

## Git

- Never add a `Co-Authored-By:` trailer (or any other Claude / AI attribution line) to commit messages or pull request descriptions.
