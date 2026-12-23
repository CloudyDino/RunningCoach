# RunningCoach migration slice plans

There are no users or app-generated plans to migrate; Tauri/Svelte starts fresh. Run all parity suites against the final Kotlin oracle before cutover. Then freeze the golden fixtures, record the oracle commit in `docs/PARITY.md`, delete Kotlin from the tree (it remains in Git history), and promote `tauri-app/` to the root. These plans are implementation handoffs, not authorization to publish or write to a live account.

| Slice | Scope | Agent-hours |
|---|---|---:|
| [00-foundation](00-foundation.md) | Architecture, shared contracts, toolchain, storage/transport and test foundations | 88–131 |
| [01-sign-in-and-athletes](01-sign-in-and-athletes.md) | Credentials, OAuth, account/athlete lifecycle | 44–68 |
| [02-dashboard](02-dashboard.md) | Dashboard reads, fitness, charts and readiness | 33–48 |
| [03-plan](03-plan.md) | Plan builder, preview and planned writes | 80–116 |
| [04-calendar-read](04-calendar-read.md) | Calendar grid, phone agenda and workout details | 22–33 |
| [05-calendar-write](05-calendar-write.md) | Move, swap, delete and write recovery | 61–88 |
| [06-suggestions](06-suggestions.md) | Analysis, review, Accept and realignment | 65–97 |
| [07-settings-and-time-off](07-settings-and-time-off.md) | Preferences, time off, injuries and availability | 22–36 |
| [08-packaging-and-release](08-packaging-and-release.md) | Signed desktop installers, updater and release recovery | 23–37 |
| [09-web-deploy](09-web-deploy.md) | Same-path Pages switch, PWA, OAuth and Safari | 17–28 |
| [10-parity-qa-and-cutover](10-parity-qa-and-cutover.md) | Full parity, QA, fixture freeze, root promotion and release switch | 51–82 |
| [11-kotlin-compat-cleanup](11-kotlin-compat-cleanup.md) | Remove Kotlin-only interop from Rust/Svelte; identify post-cutover simplifications | 28–42 |
| **08–10 subtotal** | Excludes external scheduling/approvals | **91–147** |
| **00–07 subtotal** | Foundation and screen slices | **415–617** |
| **00–11 total (pre-cutover)** | Excludes external scheduling/approvals and optional post-cutover work | **534–806** |
| Optional post-cutover (11 P4 renames, P6–P7) | Not required for cutover | 7–12 |

## Batch handoffs and execution order

```mermaid
flowchart TD
  subgraph Start["Independent starts and development against fakes"]
    F1["00 F1 · Native transport"]
    F5A["00 F5a · Synthetic upstream and auth"]
    K1["11 K1 · Fresh versioned store"]
    K4["11 K4 · Typed reservations"]
    C4A["04 A · Calendar read contract"]
    D2A["02 A · Week-progress mapper"]
    R1A4["01 A4 · Athlete summary"]
    FakeUI["03/05/06/07 · Build UI/holders against typed fakes"]
    C4A --> D2A --> R1A4
  end
  subgraph Integrate["Merge implemented contracts, then enable real routes"]
    F2["00 F2 · Preference contract"]
    F6A["00 F6a · Store status and pending(scope)"]
    F6B["00 F6b · Journal and guarded recovery"]
    F5B["00 F5b · Stateful write fake"]
    Auth["01 A1–A3 · Auth/session, synthetic merge gate"]
    Screens["Authenticated screen integration"]
    P3Early["03 1b · Record/details codec and plan probe"]
    P3B2["03 batch 2 · Plan writer"]
    P3B3["03 batch 3 · Goal/ceiling writes"]
    P3B4["03 batch 4 · Away/Realign revisions"]
    D2Live["02 B · Live analysis and fresh recheck"]
    C4Final["04 final · Calendar read wiring"]
    W5A["05 A · Shared write service and contracts"]
    W5B["05 B · Calendar mutation integration"]
    S7Form["07 · Shared span form"]
    W5Final["05 D · Final Calendar UI"]
    G6Injury["06 · Live injury analysis/UI"]
    G6Accept["06 · Enable Accept"]
    G6B3["06 batch 3 · Away/Realign, threshold and reports"]
    G6B4["06 batch 4 · Final UI and host checks"]
    S7B3["07 B3 · Final integration and host checks"]
    Commission["00 F6a · Commissioning enabled with plan/span probes"]
    Clean["11 · Clean-start cleanup complete"]

    Auth --> Screens
    P3Early --> P3B2 --> P3B3
    P3B2 --> P3B4
    P3Early --> D2Live
    P3Early --> C4Final
    P3Early --> W5B
    W5A --> W5B
    W5A --> S7Form
    W5A --> G6Injury
    W5B --> W5Final
    S7Form --> W5Final
    S7Form --> G6Injury
    D2Live --> W5Final
    D2Live --> G6Accept
    P3Early --> G6Accept
    P3B2 -->|shared live verification| G6Accept
    Screens --> D2Live
    Screens --> C4Final
    P3Early -->|plan probe| Commission
    W5B -->|span probe| Commission
    P3B3 --> G6B3
    P3B4 --> G6B3
    G6Accept --> G6B3
    G6Injury --> G6B3
    G6B3 --> G6B4
    S7Form --> S7B3
    P3B3 --> S7B3
    G6B3 --> S7B3
  end
  K1 --> F2
  K4 --> F2
  K1 --> F6A
  K4 --> F6A
  K4 --> F6B
  F6A --> F6B
  F5A --> F5B
  F1 --> Auth
  F5A --> Auth
  F2 --> Auth
  F6A -->|01 A1 pending inspection| Auth
  F2 --> P3Early
  F5B --> W5A
  F2 --> W5A
  F6B --> W5A
  D2A --> D2Live
  C4A --> C4Final
  FakeUI -. informs .-> Screens

  R["08 · Signed desktop and updater evidence"] --> Q["10 · Final parity and QA gate"]
  B["09 · Pages, live staging OAuth and browser evidence"] --> Q
  Live["Integrated candidate · all real routes and clean-start behavior"] --> Q
  R1A4 --> Live
  D2Live --> Live
  C4Final --> Live
  P3B3 --> Live
  P3B4 --> Live
  W5Final --> Live
  G6Injury --> Live
  G6Accept --> Live
  G6B3 --> Live
  G6B4 --> Live
  S7B3 --> Live
  Clean --> Live
  Commission --> Live
  Live --> R
  Live --> B
  Q --> X["10 D · Freeze goldens, remove Kotlin and promote root"]
  X --> Y["10 · Approved publish and immediate production smoke"]
  Y -. post-cutover .-> L["11 · Deferred simplifications"]
```

1. **Start in parallel:** 00 F1/F5a and 11 K1/K4 can start independently. Both F2 and F6a require K1 and K4; F6b additionally follows F6a. Start 04 A, then 02 A and 01 A4 without waiting for authenticated screen integration. Other screen UI/holder work can start against typed fakes. This is not permission to merge incomplete producers into live routes.
2. **Integrate producers before consumers:** 01 A1 needs F6a's `pending(scope)` for durable-state inspection, not F6b; land 01 A1–A3 with synthetic auth before authenticated screen wiring. Land 03 1b's implemented record/details codec and read contract before its batch 2, final 02/04 wiring and 05 B; keep goal/ceiling writes in 03 batch 3. Enable commissioning only once 03 1b's plan probe and 05 B's span probe are registered. Start 05 A once its foundation batches are ready, without waiting for Plan or authenticated screen wiring; it supplies 06's live injury analysis/UI and enables the 07 shared form, which 05 D and 06's injury UI consume. 05 D also requires 02 B. Enable 06 Accept only after 02's live analysis/fresh recheck and 03's record and shared verification contracts are real.
3. **Collect release evidence:** start 08 A, 09 A and 10 A's manifest/harness work in parallel as their tooling lands; 00 owns the loopback fake and installed-app runner. The integrated candidate additionally waits for 03 batch 4, 06 batches 3–4, 07 B3 and 11's completed clean-start cleanup, not only their earlier contracts. Rerun owned feature suites, not a second port. 08 owns desktop performance, 09 owns browser performance and the approved pre-switch live OAuth check, and 10 consumes those results. After final parity passes, 10 D freezes the goldens, removes Kotlin/Gradle and live regeneration, and verifies the promoted root. Cutover is complete only after the approved release smoke, including the exact production OAuth callback; 11's deferred simplifications follow it.

### Suite and evidence ownership

| Suite or evidence | Producer | Consumers |
|---|---|---|
| Safety primitives, common write matrix driver, loopback and installed-app harnesses | 00 | 01–07 and 09/10 reuse the harnesses; no second driver or fake |
| Synthetic authentication and roster | 01 | Authenticated slices and 09/10; not live OAuth evidence |
| Analysis reads and fresh recheck | 02 | 03, 05 and 06; rerun for release |
| Plan-only paths and `AwayRevisionConflictTest` | 03 | 05/06 and release regression |
| Read-only Calendar holder | 04 | 02, 05 and release regression |
| Calendar/availability mutations and recovery | 05 | 06/07 and release regression |
| Shared span editor policy | 07 | 05/06 and release regression |
| Desktop packaging, updater and performance | 08 | 10 consumes release evidence |
| Built Pages assertions, browser performance and approved live staging OAuth | 09 | 10 consumes pre-switch evidence and gates the exact production callback smoke |
| Screenshot comparison, cross-slice installed journeys, fixture freeze and cutover smoke | 10 | Release approval; uses the existing feature suites and evidence above |

## Per-slice definition of done

- Delivered only the declared screen/flow and platform adapters; both native and web production paths use real typed services as applicable. Removed only owned `// BACKEND:` stubs/`UI_STUBS.md` rows; unavailable capabilities refuse explicitly.
- Kotlin behavioral mapping is traceable, deterministic domain fixtures pass bit-exact parity where required, and visual states/semantics/accessibility have evidence. Kotlin storage formats are not a parity gate. Targeted type-check/build/tests and the agreed integration gate pass; document intentional differences and unperformed checks.
- Writes fail closed on stale reviews, missing authority, unavailable storage/locks and pending conflicts. Persist intent/reservations before sending, test landed-but-lost response and recovery against synthetic fake, no blind replay. No real credentials or athlete data in automated evidence.
- Update relevant inventories/docs, attach evidence and remaining blockers to the handoff; merge only dependency-appropriate batches. Release/cutover slices additionally prove fresh install/sign-in, installed/browser checks and the release recovery described in their plans. Completeness is not publication.

## Using kickoff prompts

1. Read the brief and slice, then confirm the landed prerequisites and the coordinator-provided `tauri-migration` integration commit. Paste the slice's **Agent kickoff prompt** into a new project session and provide the slice and necessary evidence. From a local clone, create a dedicated implementation worktree at that integration commit; run every implementation command there, not in the shared checkout. For Kotlin checks, create a separate detached oracle worktree at the pinned Kotlin SHA; do not use that SHA as the implementation base.
2. Run the stated batch only. Use its repo-relative paths and verification commands; build Wasm when real web adapters are exercised, and verify focused test selections run at least one case. Report blockers explicitly. Commit verified changes with the stated message/trailer, synthetic data and no private strings; never push generated branches. Review the evidence before integrating, then start the next batch from its updated integration commit.
3. Avoid overlap on shared services, persistence and workflow files. Coordinate platform promotions after affirmative release approval and recovery rehearsal. Pin the final Kotlin commit and historical reproduction instructions in `docs/PARITY.md`; keep the frozen goldens and native tests in current CI, not Java or Gradle.
