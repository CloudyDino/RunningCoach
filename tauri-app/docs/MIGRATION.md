# Migration inventory — what is ported and what is pending

The Kotlin app in `../app` is the behavioural oracle. This file tracks the port's progress against it.
"Ported" means the calculation logic is in Rust with tests mirroring the Kotlin `commonTest` cases; it does
**not** mean the feature is user-facing yet (the UI is deliberately minimal — see `DECISIONS.md`).
Bugs found while porting and improvement opportunities are marked down in `PORTING_NOTES.md`.
The remaining work is split into vertical-slice plans with kickoff prompts in [`slices/`](slices/README.md).

## Ported

### Domain — calculation core (`crates/domain`)

| Kotlin file | Rust module | Notes |
|---|---|---|
| `Vdot.kt` | `vdot.rs` | VDOT, VO₂, pace zones, bisection solver |
| `VolumeMath.kt` | `volume_math.rs` | unit slack, floor/whole/ceil units |
| `DecimalFormat.kt` + `Format.kt` (JVM) + `WasmDecimalFormat.kt` | `decimal_format.rs` | shortest-decimal rounding; **Java differential oracle, 10,072 doubles, bit-exact**; also `kotlin_double_to_string` (JVM `Double.toString` parity, denormal deviation — see DECISIONS) |
| `TimeFormat.kt` | `time_format.rs` | duration, pace, goal-time parsing |
| `VolumeFormat.kt` | `volume_format.rs` | volume presentation |
| `DistanceBand.kt` | `distance_band.rs` | standard race distance bands |
| `CalendarMath.kt` | `calendar_math.rs` | Monday maths, week indexing, plan weeks |
| `DateStretch.kt` | `date_stretch.rs` | consecutive-day stretches |
| `EnglishDateFormat.kt` | `english_date_format.rs` | `d MMM yyyy` presentation |
| `WorkoutModel.kt` + `WorkoutVolume.kt` | `workout_model.rs` | steps, repeats, zones, volume |
| `RunActivity.kt` | `run_activity.rs` | completed activity, pace |
| `WeekVolume.kt` | `week_volume.rs` | weekly volume grouping |
| `TaperShape.kt` | `taper_shape.rs` | taper weeks, race-week shapes, sharpener |
| `TrainingMethod.kt` | `training_method.rs` | Daniels + Singles methods, bands, caps |
| `DanielsBands.kt` | `daniels_bands.rs` | Daniels weekly-mileage bands, long-run cap |
| `ProgressionRule.kt` | `progression_rule.rs` | build levels, rise caps, baseline run |
| `PlanType.kt` | `plan_type.rs` | RACE/BASE/MAINTENANCE/POST_RACE answers |
| `PlanGoal.kt` | `plan_goal.rs` | goal types, weeks, last day |
| `PostRace.kt` | `post_race.rs` | recovery days, shares, max runs |
| `GoalPrediction.kt` | `goal_prediction.rs` | predicted goal time, away adjustment |
| `RunSpikeGuard.kt` | `run_spike_guard.rs` | rolling single-run limit + `withPostRace` (used by the rules engine and verifier) |
| `Anchor.kt` + `ManualRaceResult.kt` | `anchor.rs` | fitness anchor selection, normalisation, easy-run estimate |
| `DayAvailability.kt` | `availability.rs` | availability enum + day cap |
| `AvailabilityRules.kt` | `availability_rules.rs` | parse/effective/day rules |
| `HardDays.kt` + `WorkoutKind.kt` | `hard_days.rs` | race windows, hard-day classification |
| `PlanAvailability.kt` | `plan_availability.rs` | resolved availability + `around` (resolves from `CalendarSpan`s) |
| `GradedReturn.kt` + `ReturnWindow` + `ReturnShares` | `graded_return.rs` | graded return after time away (kinds, window, shares, caps, strides) |
| `GoalMove.kt` + `GoalBeforeLayoff.kt` + `GoalUpdate` | `goal_move.rs` | how time away moves a race goal |
| `DisplayDateParse.kt` | `display_date_parse.rs` | java.time-compatible `d MMM yyyy` / ISO date parser (**year-range deviation**, see DECISIONS) |
| `WeekLevels.kt` | `week_levels.rs` | plan week levels (build/peak/taper ladder) |
| `DownWeekMath.kt` | `down_week_math.rs` | down-week share + candidate selection |
| `NewTerritoryMath.kt` | `new_territory_math.rs` | new-territory cap + hold week |
| `DownWeeks.kt` | `down_weeks.rs` | eligible down weeks, size from the week before |
| `NewTerritory.kt` | `new_territory.rs` | peak week of a new-territory plan's past year |
| `HeldDays.kt` | `held_days.rs` | how time away and limited days hold a week's runs |
| `PlanSpec.kt` | `plan_spec.rs` | the validated plan request: taper, weeks, folder dates |
| `DanielsPlanBuilder.kt` | `daniels_plan_builder.rs` | Daniels sessions, strides, hill sprints, peak shape |
| `SinglesPlanBuilder.kt` | `singles_plan_builder.rs` | Copeland sub-T rotation, race week, sharpener |
| `PlanGenerator.kt` | `plan_generator.rs` | **the generator**: `PlanContext`, `Layout`, `RaceWeek`, `Shape`, `Week`, `Draft`, `Roles`, `Schedule`, `GeneratedPlan`, `pickSpaced`, `volumeOf` — verified against the [2,700-case Kotlin JVM corpus](PARITY.md) |
| `LaterRaceDate.kt` | `later_race_date.rs` | later-race date shift |
| `LaterRaceNote.kt` | `later_race_note.rs` | later-race note message |
| `WorkoutEncodability.kt` | `workout_encodability.rs` | whether a workout can be written back out (amount + pace, stride/hill exempt) |
| `WorkoutEncoder.kt` | `workout_encoder.rs` | steps → intervals.icu workout text (**`Result`-returning**, see DECISIONS) |
| `TitleDeriver.kt` | `title_deriver.rs` | workout title from parsed steps (**`Result`-returning**, see DECISIONS) |
| `PlanIntent.kt` | `plan_intent.rs` | what a plan meant its weeks to be: return windows, run caps, exempt/held week indexes |
| `PlanRequest.kt` | `plan_request.rs` | what the user asked for; ten required fields, seven defaulted |
| `RacePlanFit.kt` | `race_plan_fit.rs` | race needs vs a generated plan: `RaceNeeds`, `PlanFit`, `fit`/`meets`/`buildsFurther` |
| `SafeBuildWarning.kt` | `safe_build_warning.rs` | the non-blocking ceiling-above-safe-ramp notice and its message |
| `PlanRequestValidator.kt` | `plan_request_validator.rs` | `validate`/`check`/`resolve`/`fitted`/`withHold`/`minimumCeiling` + every field error message |
| `PlanReadiness.kt` | `plan_readiness.rs` | how a generated plan fits its race; **plain fns, not `suspend`** (see DECISIONS) |
| `RecentRunPattern.kt` | `recent_run_pattern.rs` | `RunPattern`, `PLAN_RUNS_PER_WEEK` and `recentRunPattern` (the median run days, run-day share and long-run day inference) |
| `RaceReadiness.kt` | `race_readiness.rs` | readiness tiers: `ReadinessSignals`, `note`, `baseNote`, `suggest`, `failures`, `completionWeeks`, `minimumWeeks`, the note's `lines` |
| `SpanKind.kt` | `span_kind.rs` | multi-day calendar category; `illness` is SICK/INJURED |
| `CalendarEvent.kt` | `calendar_event.rs` | a calendar event covering `date`..`last_date`; WORKOUT/RACE_A/B/C categories |
| `CalendarSpan.kt` | `calendar_span.rs` | a span's covered days + `EventSpans` (`covering`/`spans`) + `InjuryCalendarReport` |
| `FolderCalendar.kt` | `folder_calendar.rs` | `FolderCalendar` + `CalendarMapper.folderCalendar` (`FolderSnapshot` is in `folder_snapshot.rs`) |
| `Availabilities.kt` | `availabilities.rs` | `resolve`/`resolveRange` from plain spans |
| `EventStatus.kt` | `event_status.rs` | `EventState`, `EventStatus`, `eventStatuses` |
| `CalendarEventRanges.kt` | `calendar_event_ranges.rs` | `lastCoveredDay` (exclusive end) + `overlapping` |
| `CalendarPlanNotes.kt` | `calendar_plan_notes.rs` | race-day + recovery hand-off notices |
| `CalendarConstants.kt` | `constants.rs` | its only constant `DAYS_PER_WEEK` already lives in `constants.rs` |
| `Revisable.kt` | `revisable.rs` | whether an Away card's revision can be written, and why not |
| `RuleIds.kt` | `rule_ids.rs` | the rule ids a suggestion carries |
| `ThresholdBasis.kt` | `threshold_basis.rs` | what the threshold card rests on (display only) |
| `RevisionOp.kt` | `revision_op.rs` | what a revised plan does to its workout: `Remove`/`Replace` |
| `MoveLabels.kt` | `move_labels.rs` | move-violation labels accepted deviations answer for |
| `ReturnShares.kt` | `return_shares.rs` | shared shares of a week's volume |
| `DateFormat.kt` | `date_format.rs` | `formatShortDate`/`formatDisplayDate` over the English formatters |
| `ManualRaceResult.kt` | `manual_race_result.rs` | a race result the user entered by hand |
| `GoalBeforeLayoff.kt` | `goal_before_layoff.rs` | the goal a layoff moved, + `GoalUpdate` |
| `RealignInput.kt` | `realign_input.rs` | what an applied plan was built from, + `realignable` |
| `AcceptedDeviation.kt` | `accepted_deviation.rs` | an accepted move violation, + `AcceptedDeviations.live` |
| `WorkoutZones.kt` | `workout_zones.rs` | step zoning by label/intensity/pace: `leafZone` (both overloads), `statedZone`, `mainZoneOf`, `labelledPaces`, `isLabelled`, `isFullyLabelled`, `isRaceLeaf` |
| `WorkoutKindClassifier.kt` | `workout_kind_classifier.rs` | workout kind in priority order: RACE / titled LONG / QUALITY / `long` / EASY |
| `ClassifiedWorkout.kt` | `classified_workout.rs` | a dated workout with its kind and per-zone volume |
| `AnalysedPlan.kt` | `analysed_plan.rs` | a folder's classified workouts: `weekCount`, `leadInWeeks`, `week`, `weekVolume` |
| `WorkoutClassifier.kt` | `workout_classifier.rs` | `classify` (both overloads), `classifyCalendar`, `zoneIn`, the long-run-share violation trio, and the zone delegations |
| `InjuryReport.kt` | `injury_report.rs` | `InjuryReport` + `INJURY_NIGGLE_THRESHOLD`, `mergeInjuryReports`, `calendarInjuryReports`, `CompletedWorkout` |
| `Wellness.kt` | `wellness.rs` | `WellnessRecord`, `WellnessSeries`, `wellnessSeries` |
| `VolumeHistory.kt` | `volume_history.rs` | `basis`, `currentVolume`, `leftOut`, `peakWeek`, `longestRun`, `restricted` |
| `Analytics.kt` | `analytics.rs` | the dashboard facade: `weeklyVolumes`, `effectiveCeiling`, `volumeBasis`, `longestRun`, `weeksWithRuns`, `recentRunPattern` |
| `FolderWorkout.kt` | `folder_workout.rs` | `FolderWorkout`, `folderWorkouts`, `revisionWorkouts` |
| `ChangeableDay.kt` | `changeable_day.rs` | `firstChangeableDay` |
| `RebaseLevels.kt` | `rebase_levels.rs` | `rebaseLevels` |
| `ChangedLongestRuns.kt` | `changed_longest_runs.rs` | `RevisionRun`, `withChangedLongestRuns` |
| `RevisionNames.kt` | `revision_names.rs` | `RevisionNames.name` (short-date folder name, suffixes while taken) |
| `PlanLevelsCore.kt` | `plan_levels_core.rs` | `planLevels` (stored levels, else derived from the basis) |
| `PlanLevels.kt` | `plan_levels.rs` | the four-argument `planLevels(AnalysedPlan, …)` overload |
| `PlanRevision.kt` | `plan_revision.rs` | `RebasedWeeks`, `LAST_WEEK`, `rebase` (+ the facade delegations) |
| `AnalysisInput.kt` | `analysis_input.rs` | everything one analysis reads: `judgesWeek`, `firstChangeableDay` |
| `SuggestionDiff.kt` | `suggestion_diff.rs` | `PlanDiffLine`, `WorkoutSnapshot`, `Change`, `DiffLine`, `diffLines` (LCS + noise strip) |
| `Rule.kt` | `rule.rs` | `ProposedChange`, `Rule` (every rule, its id/category/change/check/methods/planTypes/label/violation) |
| `WeekEdit.kt` | `week_edit.rs` | one workout changed by a week card |
| `RealignDiff.kt` | `realign_diff.rs` | `DiffWorkout`, `realignDiff` (week-by-week comparison) |
| `RealignProposal.kt` | `realign_proposal.rs` | `RealignedPlan`, `RealignProposal` (`plan`, `shifted`, `acceptable`) |
| `SuggestionAction.kt` | `suggestion_action.rs` | what accepting a suggestion does |
| `Suggestion.kt` | `suggestion.rs` | one coaching suggestion + `diff()` |
| `Fingerprint.kt` | `fingerprint.rs` | `fingerprint` (rule, target, SHA-256 of text + compared values) + `sha256Hex` |
| `RuleTable.kt` | `rule_table.rs` | `RuleCheck`, `PlanFinding`, `FindingDetail` |
| `DeviationCarry.kt` | `deviation_carry.rs` | `IndexedValue`, `DeviationCarry`, `carryDeviations` |
| `DeviationAcknowledgement.kt` | `deviation_acknowledgement.rs` | `acknowledgesDeviation` |
| `PlanDeviations.kt` | `plan_deviations.rs` | the deviation facade: `storedReason`, notes, `live`, `involving`, `acknowledges`, `carry` |
| `WorkoutTextEditor.kt` | `workout_text_editor.rs` | `edit` (+`edit_in_unit`), `normalised`, `as_written` — line-preserving workout-text rewrites |
| `rules/RuleDraft.kt` | `rule_draft.rs` | `RuleDraft` (+`about`), `wholePercent`, `percentageAboveLimit`, `easyLeaf` (+`easy_leaf_at_pace`), `ownEasyPace`, `easyOfEqualDuration`, `shortened`, `extended`, `WrittenAmount`, `easyVolume`, `workoutVolume`, `runningVolume` |
| `rules/WeekSpread.kt` | `week_spread.rs` | `WeekCut`, `FirstCut`, `SpreadLimits`, `WeekSpread`, `shownVolume`, `WeekSpreads.easyFloor`, `WeekSpreads.spread` |
| `rules/LayoffRule.kt` | `layoff_rule.rs` | `LayoffRule.rule0`, `.layoff`, `.missedStretches`, `.preBreakMean`, `NEW_RACE_ADVICE`, `CITATION` |
| `rules/QualityRules.kt` | `quality_rules.rs` | `QualityRules.rule3`, `.rule4`, `.rule6`, `.threshold`, `.withinCaps` (+ the private cap/rep-search helpers) |
| `rules/InjuryRules.kt` | `injury_rules.rs` | `InjuryRules.rule8`, `.confirm`, `.rule7` (+ the private cut-marker, hill-drop and citation helpers) |
| `rules/LimitedRule.kt` | `limited_rule.rs` | `LimitedRule.drafts` (+ the private eased/shortened-to-cap/draft helpers) |
| `rules/CalendarRules.kt` | `calendar_rules.rs` | `CalendarRules.hardDays`, `.unavailableDays`, `.paces`, `PACE_TOLERANCE_SEC_PER_MI` (+ the private Hard/eased-session/move-advisory/band helpers) |
| `rules/AwayRule.kt` | `away_rule.rs` | `AwayRule.drafts`, `.changes` (+ the private resolve/card/revision/returned/rewritten/move/fits/vPre helpers) |
| `rules/VolumeRules.kt` | `volume_rules.rs` | `VolumeRules.rule1`, `.calendarRule1`, `.spikeRules`, `.weekLimits`, `.perRunCuts`, `.rule2`, `.calendarRule2`, `.rule5`, `.spikeShortened` (+ the private rises/riseCapOf/weekCuts/spreadLimits/weekDraft/perRunChain/chainNeed/spike*/longRun* helpers) |
| `RulesEngine.kt` | `rules_engine.rs` | the rules engine: workout-editing helpers (`snapshot`, `editedWorkout`, `editedPlanWorkout`, `writtenWorkout`, `stepsText`) + injury-reports cluster (`activeInjury`, `injuryReports`, `calendarReports`) + `calendarDrafts` + `planWeekLimits` + the analysis/suggestion/planChecks layer (`analyse`, `analyseCalendar`, `planChecks`, `planChecksGenerated`, `planFindings`, `planFindingTargets`, `displayOrder`) |
| `Realigner.kt` | `realigner.rs` | the realigner: `realignable`, `propose` (rebuild from the first day, or shift later by whole weeks), `fingerprint`, `comparedValues` (+ the private `rebuild`/`shift_later`/`goal` helpers) |
| `rules/RealignRule.kt` | `realign_rule.rs` | the automatic Realign card: `drafts` (the too-hard and rule-0 layoff cards) |
| `VerificationReport.kt` | `verification_report.rs` | `CheckStatus`, `CheckResult` (+`with_status`/`with_detail`), `VerificationReport`, `CheckNames` |
| `PlanVerifier.kt` | `plan_verifier.rs` | `PlanVerifier.preWrite` (generated + analysed), `.verify`, `.verifyMove` (+ the private `AppliedPlanRef`/`VerificationScope`/`VerificationInput`/`MoveVerificationInput`/`MoveExpectedSlot`/`MoveExpectedEvent` types and every private check) |
| `CalendarWorkouts.kt` | `calendar_workouts.rs` | `CalendarSchedule` (+`fixed`/`analysis_input`), `CalendarWorkouts.schedule`/`.span`/`.isLoose`/`.isReadable` (+ the private `isRun`/`RACE_CATEGORIES`/`FOLDER_NAME`) |
| `MoveViolationLine.kt` | `move_violation_line.rs` | the first distinct finding clauses under a move violation's tag (`moveViolationLine`) |
| `MoveCheck.kt` | `move_check.rs` | the write-safety check for moving or swapping a plan workout: `MoveCheckInput`/`MoveChange`/`MoveViolation`/`MoveWeekVolume`/`MoveCheckResult`/`RuleTableInput`, `check`/`planRange`/`volumeInWeekOf`/`violationLine`/`reclassify`/`newFindings` (+ the private `blocked`/`hardBlocks`/`laidOut`/`holding`/`availability`/`capVolume`/`downWeek`/`taper`/`spacing`/`ruleTable`) |
| `DeleteCheck.kt` | `delete_check.rs` | the write-safety check for deleting a plan workout: `DeleteCheckInput`/`DeleteCheckResult`, `check` |
| `CalendarWorkoutEdits.kt` | `calendar_workout_edits.rs` | the **`LooseEdits`** object (the file keeps its name): the hard blocks and findings of moving or deleting a calendar workout that is not part of a plan — `LooseEditInput`/`LooseEditCheck`, `isRace`/`check`/`swapOnto`/`swapOntoRace`/`newFindings` (+ the private `landing`/`isPlanned`/`noTimeZone`/`finding`) |

### Domain — small untracked files (batches 33–36)

The oracle has these domain files that earlier inventories did not track. All their dependencies are
ported; they were the prerequisites for the UI/app layer. **Ported, smallest first:**

- **Batch 33:** `GeneratedFolderWorkouts.kt` (7) → `GeneratedPlan::folder_workouts` in
  `plan_generator.rs`, replacing the inline copy in `realigner.rs`'s `dropped_notes` (the deviation is
  now *fixed*, not just recorded); `UpcomingRace.kt` (36) → `upcoming_race.rs` (`find`/`distance_m`,
  both `UpcomingRaceTest` cases mirrored); `PlanNotes.kt` (39) → `plan_notes.rs` (`race_day_inside`/
  `race_day_note`/`hand_off` delegate to `calendar_plan_notes`; `long_run_start` is the new logic, its
  `SharedPlanNotesTest` case mirrored through a generated plan).
- **Batch 34:** `WellnessReadiness.kt` (140) → `wellness_readiness.rs` (`WellnessMetric`/
  `NormalRange`/`RangePosition`/`MetricReading`/`ReadinessVerdict`/`Readiness`, `assess`/`reading` + the
  private `normal_range`; all 7 `WellnessReadinessTest` cases mirrored).
- **Batch 35:** `ProjectedHistory.kt` (229) → `projected_history.rs` (`ProjectedHistory`/
  `has_future_coverage`, `is_future_start`/`history_as_of`/`build`/`projected_anchor` + the private
  `fallback_doc`/`as_seconds`/`restricted_week`; all 15 `ProjectedHistoryCommonTest` cases mirrored).
- **Batch 36:** `TrainingLoad.kt` (255) → `training_load.rs` (`TrainingLoadCalibration` +
  `MIN_CALIBRATION_RUNS`, `WorkoutLoadEstimate`, `FitnessProjectionDay` + `form()`, `estimate`/`calibrate`,
  `CTL_DAYS`/`ATL_DAYS` + `starting_values`/`project`, `FitnessStartValues`, `FitnessStartSource` + the
  private `raw_load`/`leaf_load`/`pace_load`/`median`/`values`/`update`/`decay`; all 3 `TrainingLoadTest`
  and 8 `FitnessProjectionTest` cases mirrored). With this, the "small untracked files" list is empty.

### Data / I/O — `crates/data` (batch 37)

The new `crates/data` support layer (`runningcoach-data`, 19 modules + `lib`, 114 tests). The 13 `data/`
Kotlin files map one-to-one: `Dtos.kt` → `dtos.rs` (every wire DTO, `WellnessDto::from_json`),
`AppInfo.kt` → `app_info.rs`, `IntervalsApiException.kt` → `intervals_api_exception.rs`,
`Credentials.kt` → `credentials.rs`, `CredentialChoice.kt` → `credential_choice.rs`,
`IntervalsAuth.kt` → `intervals_auth.rs` (`ApiCredentials`, `OAuthTokenResponse`, `ConnectionStatus`),
`OAuthAuthorization.kt` → `oauth_authorization.rs`, `TransportPlatform.kt` → `transport_platform.rs`
(`Transport`, `TransportFailure`, `Platform`, `oauthEncode`/`encodeURLPathPart`),
`PreferencePlatform.kt` → `preference_platform.rs`, `PreferenceRecords.kt` → `preference_records.rs`
(records + the manual `StoredPlanRecordSerializer` `Deserialize`, 17 mirrored cases),
`PreferencesAccess.kt` → `preferences_access.rs` (trait + resources + exception, 5 seam tests),
`RetiredBasisFields.kt` → `retired_basis_fields.rs`, and `IntervalsClient.kt` → `intervals_client.rs`
(retry/backoff, activity paging and dedup, the duplicate-check creates, uncertain-write rules, OAuth
exchange/revoke, the coached-athlete 403 message, key redaction; all 40 `IntervalsClientTest` and
14 `IntervalsClientWriteTest` cases mirrored over a hand-built `FakeServer` — the Kotlin
`FakeIntervalsServer` oracle). The `oauth/` Kotlin files (`OAuthPkce`, `OAuthProtocol`, `OAuthErrors`,
and the per-target `SecureRandom` actuals) map to `oauth_pkce.rs`/`oauth_protocol.rs`/`oauth_errors.rs`
+ `getrandom`. Four Rust-only support modules have no single Kotlin counterpart: `encoding.rs`
(base64/hex), `json_config.rs` (the two kotlinx.serialization JSON configs as serde attributes),
`decode.rs` (path-tracking JSON decode standing in for `JsonDecodingException`'s reported path), and
the crate's `lib.rs`.

### App — `crates/app` (batches 38–39)

- **Batch 38:** the new `crates/app` crate (`runningcoach-app`) — the tier-1 `app/` mappings, the 9 pure
  Kotlin files that turn intervals.icu DTOs and stored preference records into the plain domain types.
  `DtoMapping.kt` → `dto_mapping.rs` is the public facade; the eight delegates (`ActivityMapping`,
  `AthleteMapping`, `AwayPeriodMapping`, `CalendarMapping`, `DeviationMapping`,
  `GeneratedPlanRecordMapping`, `PlanIntentMapping`, `WorkoutMapping`) are private modules with
  `pub(crate)` functions, as their Kotlin `internal` objects are. A Rust-only `names.rs` carries the
  enum↔wire-name conversions the records need (Kotlin's enums spell themselves with `.name`/`valueOf`;
  the ported domain enums do not). `IcuText.kt` (the synthetic intervals.icu read-back helper) is
  `#[cfg(test)] mod testing`, with `docDto`/`doc` ported and `readBack` moving with tier 2. Kotlin
  `object`s become free functions; throwing paths return `Result<_, MappingError>`; Kotlin overloads
  split into distinct names and default arguments become explicit parameters (see DECISIONS batch 38).
- **Batch 39:** the rest of the app crate's tier-1 surface — the 9 pure app helper files and the 2 shape
  types: `WrittenObject` (extracted from the stateful `WriteCoordinator.kt` into its own
  `written_object.rs`), `AcceptResult.kt` → `accept_result.rs`, `WriteFailureClassification.kt` →
  `write_failure_classification.rs`, `WriteFailures.kt` → `write_failures.rs`, `MovedEvents.kt` →
  `moved_events.rs`, `ReplaceToken.kt` → `replace_token.rs`, `SuggestionText.kt` → `suggestion_text.rs`,
  `WriteReservations.kt` → `write_reservations.rs`, `HistoryAnalysis.kt` → `history_analysis.rs`,
  `PlanRecordAnalysis.kt` → `plan_record_analysis.rs`, `EncodedSteps.kt` → `encoded_steps.rs`, and the
  test-only `syntheticSuggestion` helper as `#[cfg(test)] mod synthetic_suggestion`. Kotlin extension
  properties and nullable-receiver extensions become free functions; computed properties become methods;
  the `DeletionState`/`PlanOrigin` string constants become constant modules; Kotlin default arguments
  become explicit parameters.

### App — session core and `AthleteClock` (slice 00 F3, 2026-12-23)

The F3 batch adds the one-to-one session modules from the Kotlin app:
`athlete_clock.rs`, `athlete_selection.rs`, `athlete_reads.rs`, `selected_athlete_session.rs`,
`connected_session.rs`, `app_session.rs`, `session_graph.rs`, `app_events.rs` and
`write_coordinator.rs`.

- `chrono-tz` 0.10.4 supplies compiled IANA data. Athlete dates are derived from the
  `/training-plan` zone at the supplied instant; the injected device-local date is the fallback
  for display reads, while strict browser-style policy refuses a missing or invalid athlete zone.
- `AthleteReads` accepts explicit athlete IDs for every athlete-scoped read and always uses the
  connected owner for library folders/workouts. Selection changes retain an epoch and bounded
  replay history, so A→B→A commits are rejected. `AppSession` and `SessionGraph` carry the
  connection generation, cancellation/drain guards, shared events, preferences and one per-athlete
  write coordinator.
- `PreferencesServices` and `PreferenceReadResources` use F2's scoped-only `PreferencesAccess`
  and K4's typed `ResourceSet`; no whole-store write seam is added. `OwnerProfile` reports the
  connected owner's `icu_form_as_percent` as `Value`, `Missing` or `Error`, independently of the
  selected coached athlete.
- `WriteCoordinator` is a non-waiting per-athlete gate with RAII permits, in-flight/finished
  snapshots and subscriptions. Later slices register their concrete services in `SessionGraph`'s
  typed slots; F3 provides no fake analysis or writer implementation and stops before F4
  adapters/IPC.

### Platform adapters — browser transport, desktop IPC and `Services` (slice 00 F4, 2026-12-23)

- `crates/wasm-core/src/browser_transport.rs` implements the browser `Transport` with one
  fetch per send, `cors` mode, omitted credentials, redirect refusal, no-referrer, caller-owned
  authorization only on `/api/v1`, and a single 30-second abort deadline covering response-body
  consumption. `BrowserPlatform` supplies no User-Agent and never enables automatic replay of an
  uncertain write. HTTP error statuses remain responses; fetch `TypeError` is `NetworkOrCors`.
- Tauri now manages one `ApplicationRuntime` composed from the F3 graph/events and F2 credential
  ports plus F1 `NativeTransport`. F4 exposes only `session_snapshot` and
  `recover({ pendingId, action, attestation? })`; `recover` loads the stored pending intent and
  derives its operation/resources before dispatch. The event is `runningcoach:session-state`,
  with monotonic generation/revision; the frontend subscribes before taking its snapshot.
- `capabilities/main.json` is referenced explicitly by `tauri.conf.json`, applies only to the
  `main` window, grants the generated `allow-*` command permissions plus event listen/unlisten,
  and grants no emit, shell, file, HTTP, credential or path capability. Build tests keep the
  handler, generated manifest and capability aligned; the ACL test rejects an unprivileged
  window.
- The Wasm session exports are `session_snapshot`, `session_subscribe` and `session_recover`.
  They use the same sanitized DTO/error/revision shape as Tauri. The web adapter loads generated
  Wasm only through this narrow seam.
- `services/ownership.ts` checks every `keyof Services` exactly once against the slice ledger.
  Production desktop/web entry points use `TauriServices`/`WasmServices`; unwired members emit a
  typed unavailable state and never fall through to fixtures. Scenario fixtures are reachable
  only from the dedicated `fixtures` Vite builds used by Playwright.
- CORS work is evidence-only and synthetic/loopback: the request policy is checked in Node and
  headless Chrome, including simple OAuth form exchange, authenticated `/api/v1` verbs,
  preflight-relevant headers, HTTP status pass-through and CORS/network ambiguity. No live
  endpoint was contacted. Production support remains gated as described in the F4 plan.

### App — Calendar read batch A (slice 04)

- `CalendarMonth.kt` → `calendar_month.rs`: pure `DayEntry`, span/grid/week projections,
  `entries` and `build_month`, stable selection/re-projection keys, read windows, default drawer
  choice, profile bars and pace-miss calculation.
- `CalendarAgenda.kt` → `calendar_agenda.rs`: pure week/day/span agenda grouping, rest-day
  projection and date-range labels.
- No holder, adapter, Svelte, write path or local/device Away input is part of this batch. The
  projector accepts normalized upstream events and activities only.
- The Kotlin-generated `calendar-read-corpus.tsv` compares grid shape, ordered entries, weekly
  status/volume, upstream span coverage, agenda rows, unapplied-plan behavior, folder alignment
  and exclusive-end cases from oracle `38fc347a`.

### App — Dashboard read inputs batch A (slice 02, 2026-12-23)

- `DashboardHolder.kt`'s read-input phase maps to `dashboard_holder.rs`: one captured
  owner/athlete/selection-epoch scope supplies the explicit identity for the plan, 12-week
  activity and wellness reads, and the athlete-local two-week-ahead wellness end. Plan-context
  reads use that same athlete for the widened event window and the connected owner for folders
  and workouts.
- A failed owner-folder read remains an explicit result so the later holder can retain only the
  matching-local fallback. Workout and event failures remain phase errors. A stale A→B→A
  selection is rejected from the captured epoch before the read result is returned.
- `DashboardFigures.kt`'s pure `weekProgress` maps to `dashboard_figures.rs::week_progress`,
  consuming 04 A's `DayEntry`/`EntryState` and returning the exact run/planned/done/missed/to-go
  contract for 01 A4. This batch has no holder publication, Svelte, bridge or write behavior.
- `tests/dashboard_read_inputs.rs` drives the real `IntervalsClient` and F1 `NativeTransport`
  through F5b's loopback fake. It asserts exact athlete/owner GET paths, date ranges, zero
  writes, A→B→A rejection and the retained owner-folder failure.

### App — Calendar read batch B (slice 04)

- `CalendarHolder.kt`, `CalendarSession.kt` and the read half of `CalendarState.kt` → the
  app-owned `calendar_session.rs`, `calendar_holder.rs` and `calendar_state.rs`.
- The holder uses `AthleteReads` for explicit owner/athlete GETs, owns separate refresh/month/folder
  generations plus the committed source revision, reprojects opaque selection keys, and preserves
  live events/spans across unavailable plan settings. It performs no Calendar writes and reads no
  device-local Away state.
- Native and Wasm expose `calendar_refresh`, `calendar_show_month`, `calendar_select_folder` and
  `calendar_select_entry`; the 04-owned TS adapter composes `CalendarBridge` with 00's refresh and
  subscription lifecycle. The read snapshot includes metre-based weeks and typed selection/default
  drawer data, while 04 C still owns Svelte projection and stub retirement.
- The 03 1b record/details reader is an explicit unavailable `CalendarPlanReads` seam. Its
  method/moved/deletion/prior-origin pieces are not inferred in this batch.
- The 14 owned `CalendarHolderContractTest` read cases, stale A→B→A request guards, strict opaque
  key parsing, partial activity-detail failure and a real F1/F5b native loopback integration are
  covered.

### App — Calendar read final wiring (slice 04)

- `CalendarHolder::from_session` now injects 03 batch 1b's concrete `SharedCalendarPlanReads` for
  both desktop and web. Method, moved-link, complete-deletion and prior-origin data are consumed
  only from owner/athlete/folder-bound records; foreign, absent, malformed and unreadable records
  remain non-owned state while live events still render.
- Month-only navigation refreshes the validated plan read for the returned event IDs. No-plan
  selections no longer emit `PLAN_SETTINGS_UNKNOWN`, while selected folders without trustworthy
  records do. The production unavailable read adapter is retired.
- The native loopback gate seeds a real scoped plan record through the production constructor and
  checks the method label. Holder tests use `SharedCalendarPlanReads`, including a mapping-refresh
  case; the fixture remains presentation-only and no longer forces prior-origin false.

### Domain — the `RuleFixtures` fixture batch (batch 40)

- **Batch 40 (sub-batch A, 2026-12-21):** the JVM-only fixture infrastructure and the five JVM-only rule
  tests that waited on it. `RuleFixtures` (the `object` inside `RulesEngineTest.kt`) →
  `#[cfg(test)] mod rule_fixtures` and `WeekCards.kt` → `#[cfg(test)] mod week_cards`, both in
  `crates/domain/src/`; mirrors of `LayoffRuleTest` (34) → `layoff_rule.rs`, `InjuryRulesTest` (18 +
  1 parameterized × 4 rows) → `injury_rules.rs`, `LimitedRuleTest` (5) + the deferred
  `LimitedRuleCommonTest` `RulesEngine.analyse` assertions → `limited_rule.rs`, `WeekTrimTest` (21) →
  `week_spread.rs`, and `PlanDeviationTest`'s five plan-building cases → `plan_deviations.rs`.
  Sub-batch C (`AwayChecks`/`PlanGrid` → `RacePlanFitTest`) landed in batch 42; see Remaining work §1.

### Domain — the `PlanFixtures` fixture batch (batch 41)

- **Batch 41 (sub-batch B, 2026-12-21):** `PlanFixtures.kt` (657 lines, the JVM-only plan-request and
  plan-measurement helpers) → `#[cfg(test)] mod plan_fixtures` in `crates/domain/src/`, and mirrors of
  all 42 `PlanRulesTest` cases: the 26 that exercise rules 1/2/5 (volume) → a new `#[cfg(test)] mod
  tests` in `volume_rules.rs`, and the 16 that exercise rules 3/4/6/threshold (quality) → appended to
  `quality_rules.rs`'s existing test mod. Same inputs and expected values as the Kotlin; the one
  `assertTimeoutPreemptively(10 s)` case mirrors as a spawned thread with `mpsc::recv_timeout`.

### Domain — the `AwayChecks`/`PlanGrid` batch (batch 42)

- **Batch 42 (sub-batch C, 2026-12-21):** `AwayChecks.kt` (386 lines) → `#[cfg(test)] mod away_checks`
  and the `RacePlanFitTest`-facing surface of `PlanGrid.kt` → `#[cfg(test)] mod plan_grid`; mirrors of
  15 of `RacePlanFitTest`'s 16 cases → a new `#[cfg(test)] mod tests` in `race_plan_fit.rs`. `PlanGrid`
  stays a JVM-side corpus generator for `plan_parity.rs` — only the `RacePlanFitTest` surface
  (`MILE_M`, `Ceiling`, `Case`, `mile`, `anchor`, `request`, `Outcome`, `outcome`) is ported. The 16th
  case (`the search for a fix yields between plans…`) is **not** mirrored: it exercises kotlinx-coroutine
  `yield()`/cancellation, and `plan_readiness::assess` is deliberately synchronous here (Tauri runs it on
  a worker thread) — a deviation recorded in `plan_readiness.rs` and `docs/DECISIONS.md`. The Kotlin
  `desktopSchedule` test adapter is the identity in Rust, so `away_checks` calls `plan_generator::schedule`
  directly.

### Domain — the rules-engine test batch (batch 43)

- **Batch 43 (sub-batch D, 2026-12-21):** mirrors of all 34 `RulesEngineTest.kt` cases → the existing
  `#[cfg(test)] mod tests` in `rules_engine.rs`, plus `VolumeRulesCommonTest.kt`'s single case
  ("only current and future weeks receive ceiling cuts") → appended to `volume_rules.rs`'s existing test
  mod. Same inputs and expected values as the Kotlin; the two `@ParameterizedTest @EnumSource` cases
  (HOLIDAY/AWAY spans, AC 17's kinds) mirror as one `#[test]` each looping their rows. The local
  `shown()` diff regex ports through `fancy_regex` with a closure replacer mirroring Kotlin's `"$1.0$2"`.
  Batch 40's `#[allow(dead_code)]` on `rule_fixtures::limited_days` and `week_cards::week_edit_ids` come
  off — this batch's mirrors consume them.

### Review fixes (batch 44, 2026-12-22)

Fixes for the 2026-12-22 review's Rust findings (DECISIONS "Review fixes (batch 44)"):

- domain: zone maps in step order (`IndexMap`, D1), move-problem text in Kotlin's order (`IndexSet`),
  `num::kotlin_sum` for every `f64` sum (no `-0.0`), and the plan parity corpus widened to 3,165
  requests carried in full (Base, Maintenance, Post-race, availability, limited weekdays, spike-guard
  histories, the edited flag, INVALID field+message), gzipped;
- data: the intervals.icu client is `Send + Sync` natively (`maybe_send`) and panic-free on bad ids or
  unencodable bodies; the stored records keep insertion order and gain the strict
  `encodeDefaults = true` encoder (`record_formats`: browser record, plan-details payload, local file),
  held to Kotlin's bytes by `tests/record_formats.rs` over the exporter's `record-formats.tsv`; every
  record float refuses to encode when non-finite;
- app: `WriteReservations` fails closed on corrupt stored reservations.

### Data / I/O — the native transport (slice 00 F1, 2026-12-23)

The first vertical slice ([`slices/00-foundation.md`](slices/00-foundation.md) F1):
`crates/data/src/native_transport.rs`, behind the `native-transport` Cargo feature
(`dep:reqwest` + `dep:tokio`, native targets only), implements the two seams batch 37 left as
traits:

- `NativeTransport` wraps one reusable `reqwest::Client` (rustls with system trust roots, no
  insecure fallback) and sends each request exactly once: it appends the ordered query pairs with
  the crate's `oauth_encode`, sets the body content type from the `TransportBody` variant, passes
  headers and the already-encoded body through, and returns the status and body. It follows no
  redirects and adds no retries — `intervals_client.rs` still owns the retry/backoff policy. The
  deadlines are new bounds, not Ktor parity constants: 10 s connect, 15 s idle-body/read and a 30 s
  per-attempt total (which also bounds response consumption); an expired deadline is a typed
  `TransportFailure`, and failures never carry raw URLs, headers or bodies.
- `NativePlatform` answers Kotlin's desktop actual: `AppInfo::USER_AGENT` and
  `replay_uncertain_writes() == true`. The Wasm transport is slice 00 F4; the fake upstream is F5.
- Golden tests run against a hand-rolled loopback HTTP/1.1 server (synthetic credentials only):
  ordered form-encoded query appended exactly once, form/JSON content types, auth pass-through,
  case-insensitive header redaction, the typed deadline failure, no redirect following, HTTP error
  status pass-through, and a network failure whose message carries no URL or credential.

The feature is off by default and the module is doubly gated (feature + `not(target_arch =
"wasm32")`), so the Wasm gate is unchanged; the dependencies are target-gated in `Cargo.toml`.

### Test upstream — synthetic auth foundation (slice 00 F5a, 2026-12-23)

`crates/test-upstream` is the migration's single native loopback upstream. It is `publish = false`,
has no production dependants, and is exposed to `runningcoach-data` only as a native dev-dependency;
its public API is compiled out for `wasm32`. The crate ports the Kotlin `SyntheticIntervals` seed and
the F5a subset of `FakeIntervalsUpstream`: synthetic coach/coached/private/stranger athletes,
athlete profiles and sport settings, applied training plans, Basic and Bearer authorization, the
one-use OAuth grant model and revoke. A shared state machine backs both direct tests and the
loopback HTTP wrapper, so there is no second fake.

The HTTP wrapper adds the F5a authorize/approve pages the Kotlin oracle did not have: `/oauth/authorize`
returns an approval form, `/oauth/approve` creates the stateful grant and redirects with `code` and
`state`, `/api/oauth/token` consumes the code before RFC 7636 S256 validation, and
`/api/v1/disconnect-app` removes the exact Bearer credential. The server binds only `127.0.0.1`,
supports loopback-origin CORS preflights, and exposes requests and landed state changes to tests.
`TestProfile { config_dir, keychain_service, fake_base_url, clock }` supplies isolated composition
with a fixed synthetic date and keychain service.

Native integration tests drive `runningcoach-data`'s real `IntervalsClient`, OAuth exchange/revoke and
F1 `NativeTransport` against the HTTP wrapper. They cover Basic profile/plan reads, plan application,
OAuth coach-app refusal, authorize/approve redirect, successful S256 exchange, one-use rejection and
revocation. Nine support-crate tests plus three end-to-end data tests were added; the F5b full fake
state and fault injection remain pending.

### Test upstream — full state and fault scripts (slice 00 F5b, 2026-12-23)

F5b extends that same `crates/test-upstream` state machine; it does not add another fake. The
deterministic synthetic owner now includes activities and interval details, raw wellness, calendar
events, owner folders and workouts, applied-plan materialization, and all matching mutable endpoints.
Partial PUTs preserve omitted fields, explicit JSON `null` clears nullable values, full folder
documents retain unknown fields (including raw `null` values), and training-plan application creates
linked workout events when enabled by `UpstreamOptions`.

`FakeIntervalsUpstream` exposes request and landed-write accounting separately, external `edit`
seams, unknown-write-field reporting, overlap pairs and ordered `ScriptRule`s. `Faults` supplies
status/429/HTML responses, transport failure, delay/pause/hang, land-then-fail/HTML/disconnect,
landed or non-landed unreadable bodies, drop-with-rollback, external edits before or after, and
response-only JSON rewrites. Successful `/oauth/approve`, token exchange and revoke each remain a
landed write, so the existing end-to-end OAuth count stays at three.

The loopback adapter is option-aware, binds only to `127.0.0.1`, tracks and joins request workers,
cancels hanging faults during shutdown, bounds handler execution and explicitly restores blocking
mode on accepted sockets before applying its read deadline. Every HTTP response retains
`Connection: close`. `LoopbackUpstream` now accepts `UpstreamOptions` or an exact synthetic state
plus options without introducing a production URL override.

The real `IntervalsClient` plus F1 `NativeTransport` covers every F5b endpoint group and the
state/fault-visible write paths: paging and interval chunks, raw wellness, event overlap and writes,
library and settings writes, apply/delete behavior, retryable statuses, landed-but-lost or malformed
responses, disconnects, dropped writes, external edits, and the uncertain full-folder non-replay.
The support crate grows from 9 to 35 tests; the native transport integration binary grows from 3 to
7 tests. The integration binary passes 200 parallel loops and 50 single-thread loops with no
failures.

### Browser storage — safety status and pending reads (slice 00 F6a, 2026-12-23)

The F6a foundation is browser-only and lives in `crates/wasm-core/src/browser_store.rs`:

- one versioned IndexedDB database per owner, `rc.owner.<ownerId>`, with `meta`, `state` and
  `intents` stores; the state is K1's `StoredState<AppPreferences>` text, decoded and semantically
  validated in Rust with the owner. JavaScript only drives IndexedDB/Web Locks; it does not parse,
  re-encode or validate state or intent payloads.
- `BrowserOwnerStore` implements F2/K4's scoped-only `PreferencesAccess` with boxed target-aware
  futures and shared transforms: scoped loads and CAS updates, typed `ResourceSet` overlap checks,
  owner/athlete `navigator.locks` names in stable sorted order and ambiguous failure reporting.
  It does not implement the separate whole-state startup or account-metadata seams.
- `StoreStatus` applies `Ready` > `LostOrUnreadable` > `Uninitialized`; `CommissioningRegistry`
  requires a read-only probe for every enabled write operation. `commission` requires the
  `StartNewSafetyHistory` attestation, writes `rc.owner-seen.<ownerId>` before replacing the
  database, and records `unverifiedStart`. `pending(scope)` is read-only and returns only matching,
  validated `PendingIntent`s (F6b owns all journal mutation).

The feature-gated real-browser Wasm suite (`browser-tests`, headless Chrome) covers cross-frame
lock exclusion/release, marker-before-database ordering, IndexedDB CAS, persistence, corrupt and
newer metadata, missing probes, probe artifacts, scoped intent filtering and independent scoped
updates. Node Wasm tests remain available without the browser feature.

### Browser journal and recovery dispatch (slice 00 F6b, 2026-12-23)

F6b completes the F6a owner store's journal mutation and recovery seams:

- `BrowserOwnerStore` adds `begin`, `advance`, `expand`, `finish` and the lock-held
  `with_pending` wrapper. Rust validates exact typed intents, operation-owned details and
  K4 `ResourceSet` overlap inside the one IndexedDB transaction; no JavaScript intent parser or
  second conflict implementation exists.
- `BrowserOwnerStore` implements F4's `PendingIntentLookup::find(pending_id)`, so F4's existing
  `RecoveryRouter` remains the one recovery dispatch. Operation slices register F4's
  `RecoveryHandler`; F6b does not add another route or registry.
- `runningcoach-test-upstream` exports the one `WriteMatrix` / `MatrixWritePath` driver and
  `BlindPostReplayCheck`. It injects F5b faults by write index and keeps attempted requests,
  landed writes and read-only recovery counts separate. A synthetic create operation ports the
  infrastructure path; 03/05/06 contribute their operation-specific rows.
- Browser-only tests cover exact CAS and expansion, guarded scoped preference writes, F4-router
  attestation and unsupported/foreign identities, exact handler settlement, pending clear
  refusal, eviction fail-closed and an empty destructive clear. Desktop intentionally remains
  journal-free.

### Test totals

| Crate | Tests |
|---|---|
| `crates/domain` | 933 unit + 3 integration (`decimal_oracle` — the Java differential oracle over 10,072 doubles; `plan_parity`; `rule_parity`) |
| `crates/data` | 117 unit by default; 132 with `desktop-store` + `secret-store`; 126 with `native-transport`; 141 with all three features; 14 integration by default; 21 with `native-transport` (7 need it) |
| `crates/app` | 174 unit + 39 integration (`availability_write_paths`, `write_path_parity`, `calendar_read_parity`, `dashboard_read_inputs`, `generator_parity`, `calendar_holder_native`, `analysis_read`, `suggestions_summary`) |
| `apps/desktop` | 12 |
| `crates/wasm-core` | 1 native; 23 Node Wasm; 41 with `browser-tests` in a real browser |
| `crates/test-upstream` | 39 native-only |
| `packages/ui` / `web-tests` | 40 unit; Playwright 122 passed, 28 skipped |
| **workspace** | **Recounted at merge; see the latest DECISIONS entry. 1 ignored cross-process helper, exercised by its parent test** |

## 2026-12-24 — Calendar read batch C (slice 04)

- `Calendar.svelte` renders the metre-based 04 B snapshot directly for both desktop and web:
  responsive Monday–Sunday grid, phone agenda, Applied/not-applied picker state, month/Today
  navigation, opaque workout/span selection, docked/overlay/sheet detail, loading/error/notices,
  units, status, profile, notes, planned/done figures and live activity links.
- Fixture `build:fixtures` entries compose the real `AdapterServices` Calendar bridge and retain
  the legacy world only for unrelated slices. The 04-owned read members on `StubServices` now
  reject as unavailable; 05/07 mutation controls are visible but disabled in Calendar.
- `calendar-read.spec.ts` covers the adapter fixture path, grid, phone agenda, folder/month
  changes, workout/span drawers, read states and axe. The repeated selector passed 60 times
  across 5 repetitions (25 inapplicable skips); the full matrix passed 112 with 10 skips.
- `capture.mjs` now captures the docked drawer, 960 px overlay, off-target, duration,
  availability and phone-agenda states. The bundled repository does not contain the full
  oracle screenshot set, so the image comparisons remain a slice 10 evidence task; the harness
  records the exact capture names and references available to it.

Review batch 2 mirrored 411 Kotlin JVM tests in `crates/domain/src/kotlin_suites/` (one module per
Kotlin class) and added the write-path differential parity test (2):

| Kotlin suite | Kotlin | Rust |
|---|---|---|
| `RealignerTest` | 42 | 41 (AC 133 goes through `DtoMapping`; the app crate's `legacy_records_preserve_units_and_realignment_eligibility` covers it) |
| `MoveCheckTest` (incl. every DeleteCheck case) | 45 | 45 |
| `MoveCheckCommonTest` | 1 | 1 (already in `move_check.rs`) |
| `PlanVerifierTest` | 37 | 37 |
| `SharedPlanVerifierTest` | 3 | 3 |
| `TooHardPlanTest` | 33 | 33 |
| `TooHardSinglesPlanTest` | 3 | 3 |
| `PlanRequestValidatorTest` | 38 | 38 |
| `CalendarWorkoutsTest` | 34 | 34 |
| `AwayRuleTest` | 29 | 29 |
| `AwayPlanTest` | 16 | 16 |
| `ReturnLimitedPlanTest` | 29 | 29 |
| `NonRacePlanTest` | 13 | 13 |
| `PostRacePlanTest` | 13 | 13 |
| `BuildRiseCapTest` | 10 | 10 |
| `DownWeeksTest` | 12 | 12 |
| `NewTerritoryTest` | 11 | 11 |
| `RunSpikeRulesTest` | 12 | 12 |
| `RunSpikeExamplesTest` | 5 | 5 |
| `PlanGeneratorPropertiesTest` | 27 | 27 (full grid sweeps; Kotlin's 120 s pre-emptive timeout is not ported) |

Parameterized Kotlin tests are one Rust `#[test]` looping over their rows. Two Kotlin tests keep an
app-crate (`DtoMapping`) assertion unmirrored: RealignerTest AC 133 above and RunSpikeExamples'
guard-held-weeks plan-record round trip; every other assertion is mirrored.

Batch 44 added 4 domain, 2 + 7 data and 1 app test. The app-crate 59 of batch 39 are the 15 `commonTest` mapping cases, all 20 JVM `DtoMappingTest` cases, the two
`WorkoutTextEditorTest` read-back cases that waited on the mapping layer (batch 38), and batch 39's 22 —
the 16 `commonTest` helper cases plus the 6 JVM cases portable now. The domain 514 include batch 40's 84,
batch 41's 42 fixture-backed mirrors, batch 42's 15 `RacePlanFitTest` mirrors, and batch 43's 35
(`RulesEngineTest` 34 + `VolumeRulesCommonTest` 1). Both `crates/app` and `crates/data` are
`wasm32-unknown-unknown`-clean.

## Remaining work

### 1. The fixture batch — sub-batches A–D landed (batches 40–43); the parity harness remains

`RuleFixtures` is the fixture object in `RulesEngineTest.kt` (1,053 lines,
`src/test/kotlin/com/runningcoach/domain/`); with the `PlanFixtures`/`PlanGrid` helpers in
`src/test/kotlin/com/runningcoach/testing/` it builds plans through `WorkoutClassifier` for the JVM-only
rule tests. **Batch 40 (2026-12-21) ported sub-batch A**: the `RuleFixtures` and `WeekCards` fixtures
(`crates/domain/src/rule_fixtures.rs`, `week_cards.rs`, both `#[cfg(test)]`) and mirrors of
`LayoffRuleTest` (34), `InjuryRulesTest` (18 + 1 parameterized × 4 rows), `LimitedRuleTest` (5) plus the
`RulesEngine.analyse` assertions deferred from `LimitedRuleCommonTest`, `WeekTrimTest` (21), and
`PlanDeviationTest`'s five plan-building cases. **Batch 41 (2026-12-21) ported sub-batch B**:
`PlanFixtures.kt` → `#[cfg(test)] mod plan_fixtures` and all 42 `PlanRulesTest` mirrors (26 in
`volume_rules.rs`, 16 in `quality_rules.rs`). **Batch 42 (2026-12-21) ported sub-batch C**:
`AwayChecks.kt` → `#[cfg(test)] mod away_checks`, the `RacePlanFitTest`-facing surface of
`PlanGrid.kt` → `#[cfg(test)] mod plan_grid`, and 15 of `RacePlanFitTest`'s 16 cases →
`race_plan_fit.rs`'s test mod (the 16th is a coroutine test, not portable). **Batch 43 (2026-12-21)
ported sub-batch D**: all 34 `RulesEngineTest.kt` cases → `rules_engine.rs`'s test mod and
`VolumeRulesCommonTest.kt`'s single case → `volume_rules.rs`'s test mod. Still waiting:

- **The rules-engine cycle's JVM parity** — extend the parity harness and the fixture exporter to cover
  the engine's `analyse`/`planChecks` output and a realignment proposal; `rule_parity.rs` currently covers
  only the per-rule drafts.

### 2. App — the tier-2 service layer (53 files, ~11,900 lines)

The stateful `app/` services built on the tier-1 mappings and F3 session core: `MoveService`,
`AcceptService`, `AnalysisService`, `PlanWriter`, `RevisionService`, the
`*Session`/`*Recovery`/`*Context` families, and the rest. They are coroutines/`StateFlow`/`suspend`
services and move after the mappings, which every tier-2 service imports (batches 38–39). This layer also
owns:

- `IcuText.readBack` (a plan's workouts as intervals.icu lists them once written; `docDto`/`doc` are
  already in `crates/app/src/testing.rs`).
- `EncodedStepsTest`'s parameterized `every workout of a generated plan...` case, which needs
  `AcceptService.restorable` + `PlanFixtures` + `IcuText.readBack`.
- The `syntheticSuggestion`/`PlanFixtures` test infrastructure (the Kotlin `testing/` helpers).

### 3. UI — 141 files

The Svelte port lives in `packages/ui`; desktop and web inject chrome/capabilities and the same
typed [stub services](UI_STUBS.md). Sign-in and all five tabs have native-DOM implementations.
`Services` is async and pushes Kotlin-shaped holder state (`DashboardState`, `CalendarState`,
`GeneratorState`, `SuggestionsState`, `RealignState`, `TimeOffState`); screens carry no domain logic and
import no stub module, so the real backend replaces only `packages/ui/src/services/`.
The inventory lists source names relative to `src/commonMain/kotlin/com/runningcoach/ui/`,
without `.kt`. Coverage means an equivalent surface or responsibility exists; it does not
mean that every Kotlin state, copy variant, or calculation has a corresponding render.

| Kotlin files | Svelte coverage |
|---|---|
| `DashboardScreen`, `DashboardContent`, `DashboardViews`, `DashboardCards`, `DashboardFigures`, `DashboardFitness`, `DashboardReadiness`, `DashboardHolder`, `DashboardState`, `Season`, `FitnessChartView`, `FitnessFormView` | Dashboard, season, distance bars, workout profile, readiness/trends, fitness and textual chart, recent runs, paces and upcoming workouts. Uses synthetic read projections rather than reproducing Kotlin calculations. |
| `CalendarScreen`, `CalendarGrid`, `CalendarMonth`, `CalendarAgenda`, `CalendarPhone`, `CalendarHolder`, `CalendarState`, `CalendarSession`, `CalendarKeyboard`, `CalendarMove`, `CalendarMoves`, `CalendarDelete`, `CalendarDeletes`, `CalendarLoose`, `CalendarEditActions`, `LooseCalendarActions`, `CalendarRecovery`, `CalendarWriteFailure`, `WorkoutDetail`, `SpanDetail`, `SpanEditorHolder`, `SpanEditorSection`, `SpanEditorState` | Month grid with Kotlin's done/missed/off-target chips and week column, phone agenda, folder picker in the page header, workout drawer with step paces and planned-against-done table, inline Move to… and Delete checks (disabled with notes when the plan's method is unknown), drag, long-press and keyboard moves, range drag and day "Mark time off" opening the span editor in the drawer, pending-write controls. Detailed Kotlin read-back, verification and rule states are not yet mirrored. |
| `PlanScreen`, `SharedGeneratorHolder`, `GeneratorActions`, `GeneratorState`, `GeneratorSession`, `AppGeneratorSession`, `GeneratorForm`, `GeneratorInputs`, `GeneratorDefaults`, `GeneratorRequest`, `PlanTypeFields`, `PlanTypeLabels`, `RaceDistances`, `FitnessAnchorLabel`, `FormErrors`, `PlanPreview`, `PlanPreviewViews`, `PreviewChecklist`, `PlanNoticeRows`, `PlanPhase`, `ReplacePlanDialog`, `ReplaceRead`, `SharedReplaceWrite`, `PlanRecovery`, `PlanRecoveryPanel`, `RealignCard`, `RealignHolder`, `RealignState`, `RealignChartView`, `RealignText`, `RealignWeeks`, `PlanDiff` | Kotlin's single New plan page: segmented plan type, two methods, schedule and volume inputs, race results and hard efforts, preview checklist, asynchronous synthetic preview with phase-coloured volume chart and week view, Fitness and Form projection, replace review, Kotlin's write receipts, an inline Realign card from the header, and pending writes. Kotlin validation, pace targets, projections and verification details are not reproduced by the stub. |
| `SuggestionsScreen`, `SuggestionsList`, `SuggestionsHolder`, `SuggestionsState`, `SuggestionsSession`, `SuggestionsWiring`, `SuggestionsSummary`, `SuggestionTriage`, `SuggestionSummary`, `SuggestionCardText`, `SuggestionViews`, `SuggestionsRecovery`, `AcceptPendingRecovery`, `AcceptRecoveryPanel`, `AwayCards`, `ThresholdConfirm` | Group filters, analysis refresh, before/after review, receipts, accept/reject, advisory rows, calendar workouts without a plan, Away revision, Realign, threshold pace, injury report/resolution and pending writes. The stub uses small synthetic groups and does not model every advisory/write-safety reason or the AI-copy action. |
| `SettingsSections`, `AthleteSummaries`, `AthleteSummary`, `TimeOffComponents`, `TimeOffHolder`, `TimeOffSection`, `TimeOffLayout`, `TimeOffSession`, `TimeOffState`, `AwayPeriodsHolder`, `AwayPeriodsSection`, `AwayPeriodsState` | Account, replace key and log-out options, athlete list and add/remove, units/ceiling/theme/form, current and older spans and away-period edits. Credential and preference persistence is intentionally not wired. |
| `RunningCoachApp`, `ConnectedShell`, `ConnectedSessionServices`, `AppShell`, `AppLayout`, `AppChrome`, `AppPlatform`, `ConnectScreen`, `ConnectHolder`, `PhoneFrame`, `Page`, `LockState`, `Shortcuts`, `ShortcutViews`, `PendingWritesPanel` | Shared shell, capabilities, responsive rail/tab bar, sign-in, switcher, write lock, recovery panels and desktop shortcuts. Loading UI is native DOM rather than a Compose runtime overlay. |
| `ChangeCount`, `LoadRunner`, `PortableLoadRunner`, `LoadFailure`, `LoadErrorText` | Shared event subscription, `Loadable` holder state, Promise-based intents, retry and inline alerts. Typed stale-data and provider-specific failures remain backend work. |
| `Days`, `Format`, `Labels`, `Display`, `Entries` | `dates.ts`, `format.ts`, typed workout and preference states, local visible labels and CSS. Exact Kotlin rounding, all metadata and preference persistence are not yet covered. |
| `CheckRow`, `FieldRow`, `StepRow`, `components/Buttons`, `components/Containers`, `components/Data`, `components/Inputs`, `components/Layout`, `components/Strips` | Native fieldsets, inputs and buttons, shared card/grid classes and SVG figures. Individual Compose wrappers aren't ported. |
| `components/DateField`, `components/PickerLocale`, `components/PointerKind`, `components/Semantics`, `components/Sheets` | A text date field that shows and reads Kotlin's "Mon 14 Dec 2026" form, with Kotlin's messages and a "Pick a date" month grid in a native dialog; Pointer Events, semantic HTML and ARIA, native modal dialogs. |
| `components/AppIcons`, `components/Glow`, `theme/Motion`, `theme/Spacing`, `theme/Theme` | SVG icons and CSS variables, gradients, spacing and media queries. Compose drawables and motion wrappers are not used. |
| `PlanHistoryGate`, `WriteResults` | Representative no-history validation, inline write receipts and recovery. The full history warning ladder, result wording, rename and partial-write states remain gaps. |

### 4. Parity-harness follow-ups

- `PlanVerifier` is ported (`plan_verifier.rs`) but has no parity scenario yet — it is covered by unit
  smoke tests; a JVM-fixture comparison for it is a follow-up.
- JVM differential fixtures are still needed for the full `RulesEngine` analysis cycle, `Realigner`,
  `PlanVerifier`, `MoveCheck`, and `DeleteCheck` before their write paths drive production UI.
- Proptest suites remain pending. Playwright end-to-end, accessibility (both themes, every dialog and
  drawer) and web security tests run against the stubbed UI in [`web-tests`](../web-tests/).

### 5. QA scenario tests + upstream fakes

The QA scenario tests (`src/test/.../qa/`, 12 files) and the `testing/upstream` fake infrastructure
(6 commonTest files, 1,869 lines — the stateful `SyntheticIntervals` fake) move with the batches that own
their subjects (the data layer and the app services respectively).

### 6. OAuth loopback / platform adapters

The native transport and platform landed with slice 00 F1 (`native_transport.rs`, feature
`native-transport`); the keyring-backed `SecretStore` (the OS secret store) landed with slice 00 F2
(`secret_store.rs`, feature `secret-store`, native-only), mirroring `main/data/SecretStore.kt` —
the bounded blocking adapter and desktop credential ports are managed by the Tauri backend, but
commands remain a later slice. The 2026-12-23 F2 remainder adds `preferences_store.rs` and
`desktop_preferences_access.rs`: one `state.json` below Tauri's Rust-resolved `app_config_dir`,
K1 versioning and forward migration, scoped-only `PreferencesAccess`, a separate read-only startup
snapshot, an advisory lock for process serialization, and same-directory fsynced atomic replacement.
Account metadata lives in this state while credential values remain only in `SecretStore`.

The web adapters `browserCredentialStore.ts`, `browserDisplay.ts` and `browserStorage.ts` own the
fresh `rc.account`, `rc.remember` and `rc.display` records. They never read the Kotlin keys; a tab
uses its own account record or one remembered record, never a merge, and pending secrets stay in
session storage until an account owner commit. The 18 new unit cases cover the 11 oracle credential
behaviours plus version, namespace, rollback and display-record cases. The OAuth loopback server and
the Wasm transport (slice 00 F4) remain, with the desktop/web app layers. The data crate ships the
pure `oauth_pkce`/`oauth_protocol`/`oauth_errors` + `getrandom`.

### 7. Tauri command surface

The Tauri command surface grows as each domain piece lands.

### 8. Foundation CI and installed-app runner (slice 00 F7)

Merge-blocking Rust, parity and Wasm checks run on Ubuntu with pinned toolchains and Tauri's Linux
native dependencies. Four pinned `cargo-nextest` partitions cover the complete 27-test plan
property sweep without changing the corpus or assertions. The measured package-only opt-level-3
experiment did not beat the existing opt-level-2 profile, so `Cargo.toml` is unchanged.

The macOS installed-app feasibility gate chose System Events accessibility automation because
Tauri WebDriver is not available for WKWebView. `scripts/ci/macos-installed-app-smoke.sh` launches
the built `.app`, asserts the Dashboard heading is visible in the accessibility tree, rejects
automation/test-profile strings in the binary and exits. The push-only macOS bundle job is the
single runner location for later native journeys; Linux/Windows `tauri-driver`, native fake and
keyring/file integration, and F6 browser lock/IDB faults are explicit downstream TODO hooks.

## How to extend

1. Port the Kotlin file to a Rust module; map names one-to-one.
2. Mirror its `commonTest` cases as `#[cfg(test)]` tests; add a differential oracle where floats are involved.
3. Record any deviation in `DECISIONS.md`.
4. Add the Tauri command(s) that expose it, and note them here.
5. Add or extend the shared Wasm export when the web app needs the operation.

### Slice 11 K2 — C9/C10/C11 (2026-12-23)

K2 removes the new app's never-written local Away and injury preference paths, treats the four
ceiling `*_configured` fields as required wire data, and stores preference dates as typed
`NaiveDate` values. Calendar events remain the upstream source for persisted Away/injury spans;
domain and calendar injury logic is retained, while C15/old-tag work remains owned by slice 05.
There is intentionally no storage compatibility with the Kotlin app. The behavioural parity
corpora and goldens are unchanged; only the new-app stored-state v1 golden drops the removed local
fields. No C10 anchor/guard compatibility is broadened, and no K3, K5, or post-cutover work is
included.

### App — Plan builder read state (slice 03 batch 1a, 2026-12-23)

- `GeneratorDefaults.kt`, `GeneratorState.kt` and `GeneratorRequest.kt` become
  `generator/{defaults,state,request}.rs`: typed `VolumeInput` provenance, touched/prefilled
  defaults, exact field errors, next-Monday/race/availability defaults and target-neutral DTOs.
- `SharedGeneratorHolder.kt`'s read-only path becomes `generator/holder.rs`: separate selection,
  load, draft and preview revisions; stale-result refusal; real `AppSession` read composition with
  injected seams for 1b applied-plan semantics and 02 effective Form.
- Preview generation uses the ported domain generator/verifier, `ProjectedHistory`,
  `TrainingLoad`, race/plan readiness and calendar availability through
  `generator/projection.rs`. Per-workout loads and fitness/form projection are independent of the
  schedule publication state.
- The fixture-only TypeScript holder remains test infrastructure, while production 03 reads are
  explicitly unavailable until a target bridge is configured. No plan/history import, record
  codec, Create, Apply, Goal or Realign command is included.

### App — Plan records, shared details and read contract (slice 03 batch 1b, 2026-12-23)

- `runningcoach-data` now owns two fresh schemas with pinned goldens: local
  `PlanRecord.recordSchemaVersion = 1` and the canonical `runningcoach:plan-details`
  `schemaVersion = 1` block. `StoredState` v2 migrates the app's own v1 records and refuses a
  newer or malformed nested plan record.
- `crates/app/src/shared_plan_read.rs` provides the owner/athlete/current-folder bound
  `SharedPlanRead`, safe description replacement, in-memory shared-detail merging and the
  plan-details `CommissioningProbe`.
- `SharedCalendarPlanReads` backs 04's explicit seam when injected, including methods, moved and
  deleted workouts, applied moved events and prior-plan origin; 04 production construction remains
  unavailable. 03 1a's applied-plan slot now uses the same validated read where a Plan read bridge
  is installed.
- The next batch owns `PlanWriter`, verification, durable intent/recovery and the first verified
  baseline updates.
### App — checked Plan create/apply core (slice 03 batch 2, 2026-12-24)

- `FolderToWrite`, `PlanWriter`, `PlanWriteSession`, `PlanWriteMatching`,
  `PlanWriteRecovery` and `VerificationRunner` implement the reviewed create/apply path:
  exact replacement scope, duplicate-name and stale-selection refusal, folder/details/workout
  creation, optional apply, local record preparation, reviewed removals and final verification.
  The shared runner feeds the same `PlanVerifier` checks to direct and durable writes.
- Desktop retains the checked direct path and partial receipts. The browser adapter uses
  `plan-write` versioned details on F6b's journal and the exact
  `FOLDER -> FOLDER_DETAILS -> WORKOUT -> APPLY -> RECORD -> REMOVE -> VERIFY` lifecycle. Folder
  creation is adopted before the full document-details PUT because the F6b resource expansion
  requires the real folder id. Reads distinguish an adopted request, a missing request and a
  conflicting/ambiguous request.
- `check`, `sendAgain` and `release` are Plan-owned recovery actions behind F4's single route.
  Checked recovery receipts issue an exact step/fingerprint warning; sends and releases require
  that current-row challenge, and never replay a whole plan or a DELETE blindly. The browser
  session composes the handler, but no `createPlan`, goal, ceiling or Realign command is exposed.
- Native evidence covers direct receipts, duplicate/stale zero-mutation gates, race/effort local
  persistence and the shared fault matrix for 100 consecutive create paths. Wasm Chrome covers
  43 browser cases, including 100-loop intent expansion and exact attestation binding. The 84-row
  write-path parity corpus remains green.

### App — availability write foundation (slice 05 batch A, 2026-12-23)

- `AvailabilityService.kt`, `SpanFields.kt`, `SpanWriteResult.kt`, `SpanCreateRecovery.kt` and
  `SpanChangeRecovery.kt` become the app-owned availability service, checked editor ticket refs,
  versioned `availability-create` / `availability-change` details, result DTOs and read-only
  recovery dispatch. Create and change use the existing F5b client plus F6b's exact journal ABI;
  the desktop composition deliberately has no journal and the production routes remain unavailable.
- The fresh `InjuryReportMarker` / ordinary `AppSpanMarker` codec replaces permissive injury-tag
  interpretation. Legacy `runningcoach:injury:v1:*` values remain ordinary calendar events and the
  shared negative fixture is exposed by `runningcoach-test-upstream`.
- The read-only availability `CommissioningProbe` is implemented and tested but not registered;
  batch B owns enabling it with the operation. Native and Wasm command names and ACL are present,
  but return the explicit unavailable envelope and no production `AvailabilityBridge` is composed.

### App — Calendar edit capability and commissioning (slice 05 batch B)

- Added `calendar_prepare_edit` / `calendar_choose_method` with one typed capability:
  loading, ready, needsMethod, missing plan context or storage unavailable. The capability binds
  owner/athlete entry identity, committed Calendar revision and strict athlete-zone context.
- The Calendar holder consumes 03's live selected-plan read status. Valid records and loose
  no-plan entries can become eligible; foreign/malformed/unreadable context refuses. A verified
  external folder may request a constrained server-owned method choice, without persisting a
  record or enabling a write.
- Browser production registers the 05 A availability commissioning probe and consumes F6
  `Ready`/`Uninitialized`/`LostOrUnreadable` plus pending-intent status. Desktop consumes its
  per-athlete write gate. All C–E mutation routes and the `AvailabilityBridge` remain unavailable.
### Slice 01 A1 — API-key connection lifecycle (2026-12-23)

`crates/app/src/sign_in_holder.rs` ports the API-key subset of `ConnectHolder`: trimmed owner/key
validation, owner verification, offline restore, verified-owner secret/account commit and rollback,
 replace-key selection retention/fallback, active-write refusal, session cancellation/drain and
 logout keep/clear. The holder uses F2's credential/account ports, F3's session lifecycle and gate,
 F4's transports/adapters and F6a's owner-lock pending/status inspection.

Desktop now owns three narrow allowlisted commands (`auth_connect_key`, `auth_logout`,
`auth_replace_key`). Web uses a real Wasm composition around `BrowserTransport`,
`BrowserCredentialStore`, `BrowserOwnerStore` and `SignInHolder`; clear holds the owner-library
Web Lock from inspection through safety-data deletion. Production adapters never fall back to the
fixture services and publish only Settings as available while later screen holders remain
explicitly unavailable. OAuth redirects, athlete management/summaries, remembered browser
startup beyond the A1 sign-in call and A5 journeys remain pending.

The added fake-backed Playwright flow selects 6 Chromium cases against the existing
`SyntheticIntervals` loopback server and covers connect, no-profile restore, replacement, logout
keep/clear and pending-clear refusal. It passed in the focused gate and full 106/28 Playwright
suite; the full set passed 100 repetitions (600 cases), and the three logout/clear cases passed
another 100 repetitions (300 cases) after final clear-rollback hardening. Real-provider evidence,
OAuth and the pinned combined journey remain owned by later slices.

## 2026-12-24 — Slice 09 batch A: static Pages candidate

- `apps/web` now produces a production-only Svelte/Wasm artifact for the exact
  `/RunningCoach/` base. The build copies the privacy policy, PWA icons, a fixed 404 and the
  existing site stylesheet/favicon; adds light/dark `theme-color` values; and rewrites the
  generated JS/Wasm entry graph to content-addressed filenames before checking the output.
- The production build retains the A1 test-Wasm isolation scan and additionally rejects
  preview/test/service-worker resources, broad or inline CSP grants, inlined assets, incorrect
  PWA identity/icons, missing privacy disclosures, test markers, malformed base paths and bad
  `.wasm` MIME. `apps/web/dist` is the candidate, not a deployment input for this batch.
- A separate three-engine release harness uses ports 5901/5902 to serve the exact production
  artifact. It verifies privacy/PWA/CSP, hashed resource loading, top-window-only startup,
  controlling-worker refusal, 400/404 behavior and that query parameters cannot select fixture,
  fake or test modes. The nondeloying `pages-candidate` CI job uploads the candidate as a GitHub
  Actions artifact only; `.github/workflows/pages.yml` is unchanged.
- No OAuth implementation, real storage enablement, deploy secret or live Pages switch is added.
  The artifact accepts callbacks at the same-origin trailing-slash `/RunningCoach/` path required
  by 01 A3, while callback handling remains A2/A3's responsibility. Owner-approved staging origin,
  OAuth client/redirect registration, live Home Screen evidence, publication and production
  callback smoke remain pending owner approval and later batches.

### Slice 08 A — local macOS packaging and release measurements (2026-12-24)

- `npm run bundle:macos` creates host-native, release-optimized Tauri `.app` and
  `.dmg` bundles with the pinned CLI's `--no-sign` flag. It does not alter
  `tauri.conf.json`, add updater material or signing identity, or change the
  Kotlin publication workflow. `npm run icons:desktop` regenerates the Tauri
  inventory from the canonical root `icons/icon.svg`.
- The F7 installed-app smoke now accepts `fresh` and `dashboard` scenarios and
  reads the bundle ID/executable from `Info.plist`. The production fresh entrypoint
  is the default and verifies the connect heading, sign-in button and absence of
  the known automation/test hooks in the bundled binary.
- `scripts/release/measure-macos.py` mounts/copies DMGs, records compressed and
  installed sizes and checksums, interleaves process-cold Kotlin/Tauri launches,
  uses F7-style Accessibility readiness, samples idle RSS and emits median/p95
  with redacted JSON/JSONL traces. Generated traces remain ignored.
- The complete 20/20 fresh Sign-in sample is recorded in
  `docs/RELEASE_MEASUREMENTS.md`: Tauri was 9.9% of the Kotlin DMG, 12.5% of the
  installed app, 46.6% faster at p95 and 66.1% lower in median idle RSS.
  Cached-Dashboard evidence is explicitly missing because the shipping entrypoints
  do not have a synthetic production profile; batches B/C and slice 10 must not
  infer that evidence from browser fixtures or real credentials.

### Slice 01 A2 — OAuth core and desktop loopback (2026-12-24)

`SignInHolder` now owns the transport-neutral OAuth finish: the code is exchanged exactly once,
all requested scopes are checked (with WRITE satisfying READ), the provider owner is verified
with Bearer credentials, and A1's credential/account commit publishes one OAuth session. State
and verifier generation are independent and fallible. API-key takeover and cancellation are
accepted only before the durable credential commit; a delivered token that was not handed off
is revoked best effort and revoke failure remains visible.

The desktop adapter binds one IPv4-only `127.0.0.1` listener for the exact registered root
redirect, ignores malformed callbacks, closes on success/denial/cancel/timeout, and opens the
authorize URL only from trusted Rust. `auth_oauth_start` and `auth_oauth_cancel` are registered
with Tauri ACL; stale attempt IDs cannot cancel a newer attempt. A native test drives the real
fake authorize/approve page, the loopback callback, one-use exchange, Bearer profile verification
and revoke. No webview shell/opener permission is exposed.

**09/10 release checklist for OAuth.** On an owner-approved staging environment, verify
desktop loopback OAuth and the exact Pages callback, an authenticated owner/allowed coached
read, API-key fallback, revoke/logout and signed-out restart. Record date, platform, browser/OS,
route and pass/block only; never record identities, credentials, tokens or callback URLs. A missing
approved environment is `blocked`, and a failed live OAuth check blocks release.

The F7 installed-app runner still proves only one visible heading and cannot yet drive the
system-browser handoff. A5 must add the installed desktop journey: launch browser/cancel, approve
through loopback, verify the persisted keychain choice and restart unchanged. A5 also owns the
combined OAuth/remember/athlete-switch journey and screenshot/a11y evidence; 10 owns the final
installed regression. No placeholder macOS accessibility journey was added here.

### Slice 01 A3 — browser redirect and remembered startup (2026-12-24)

The browser now owns one same-tab redirect record under the fresh `rc.oauth-pending` key:
schema version, independently generated state/verifier, registered page-directory URI and
issue time. Startup consumes that record before loading Wasm, scrubs only provider query
fields with `history.replaceState`, preserves unrelated query/fragment and rejects malformed,
duplicate, stale, wrong-page or outside-10-minute callbacks. Wasm then exchanges through the
shared A2 holder; initialization errors replace the page with a visible failure and never mount
a stub.

`setRememberCredentials` is a real 01 service route. The checkbox persists immediately,
including while signed out, and A1's `rc.account`/`rc.remember` store keeps OAuth/API-key
credentials tab-only unless explicitly remembered. Browser tests cover remembered and
unremembered reload, stale post-logout callbacks, insufficient scope, save failure/revoke,
revoke failure warning, disabled storage/CSPRNG and failed core load.

Fourteen redirect/startup unit cases were added (web unit 40 → 54), and eleven Chromium OAuth
Playwright journeys passed 110/110 with the default four-worker command (`--repeat-each=10`;
330 project-inapplicable cases skipped). The browser tests also prove an API-key takeover removes
the pending OAuth callback without replacing the working session.

### App — Settings display preferences and ceiling intent (slice 07 B1, 2026-12-24)

- `settings_holder.rs` exposes the 07-owned display-only `DisplayPreferencePatch` and
  `SettingsSnapshotV1`. It reads and patches only F3's display preference resource, derives Form
  from the owner profile and the stored override, and reads the selected athlete's validated
  ceiling fields without changing plan or account partitions.
- Desktop and Wasm expose typed `settings_snapshot` / `settingsSnapshot` and
  `settings_set_preferences` / `settingsSetPreferences` adapters. The adapter refreshes Settings
  state through that narrow boundary and preserves the 01-owned account, roster and logout
  composition.
- `CeilingEdit` is a typed metres/seconds edit, carried by
  `settings_set_ceiling` / `settingsSetCeiling` for the 03 batch-3 consumer. The command remains
  fail-closed with an explicit disabled reason; neither target sends a write.
- Added 4 app-layer unit cases, 3 UI service cases and 8 project-expanded Settings Playwright cases.
  The focused selector passed 80/80 at ten repetitions; the complete matrix passed 130 with 28
  skipped.

### App — shared span policy and calendar-backed time off (slice 07 B2, 2026-12-24)

- `span_editor_holder.rs` and the TypeScript `spanEditor.ts` consumer policy accept only 05 A
  `SpanEditorTicket` authority. Their save/delete/resolve outputs contain the ticket's
  create/report intent ref or checked row ref, never a raw event ID or index. Validation covers
  category/range, the 366-day limit, 1–600 whole-minute cap edits, untouched second-precision caps,
  default-name changes, custom-name preservation, and athlete-local resolution bounds.
- `time_off_holder.rs` groups calendar-backed checked rows into current, recent 90 days and older,
  keeps stable latest-first/source/report projection, and attaches exact pending IDs with Check
  again/release recovery only. `TimeOffState` in Svelte consumes those checked Calendar rows;
  Settings removes the second Add-away entry point, retains older expansion for edits and exposes
  independent read errors.
- `SpanForm.svelte` uses the shared ticket policy for Calendar, Settings and Suggestions. 05 A
  retains every transport/journal/recovery write; production mutation routes remain unavailable.
  The strict marker decoder's legacy-tag fixture proves `runningcoach:injury:v1:*` remains an
  ordinary event with no report or resolve ownership.
- Focused B2 adds 8 Rust integration cases, shared TypeScript policy/ref cases and four Settings
  flow assertions. Calendar/Settings/Suggestions now use the same checked-ref validation boundary;
  no production write or duplicate replay control was added.
### App — Dashboard GET-only analysis batch B (slice 02, 2026-12-24)

- `AnalysisSession`, `AnalysisContext` and `AnalysedFolder` now compose F3's captured owner/athlete
  scope, F3 scoped preferences and `AthleteReads`, 03 1b's `SharedPlanRead`, 04's calendar
  schedule and 05 A's strict report marker for a single read-only analysis pass. Method hints are
  advisory input only; this path owns no preference, plan or upstream write.
- `analyse_read` returns typed serializable context and ordered plan/calendar findings. Its
  reviewed evidence is freshly reread through `recheck_fingerprint`, including ownership, folder
  start, ordered workouts and notes, record, settings excluding rejected fingerprints, and the
  other live rule inputs. `AcceptContext` remains a 06-owned type.
- `suggestions_summary` is the one per-athlete publication point for the separate actionable
  count and Dashboard rows. Selection/connection/load/page generations reject A→B→A and
  out-of-order completions; failures retain the last completed count, successful zero is known,
  removed athletes are pruned, and 06 can submit newer page results.
- Twenty-one synthetic contract tests are added: 8 analysis/fingerprint/read-window cases and 13
  summary/stale/retention cases. No consumer write tests, public command, Svelte state or fixture
  retirement is included in this batch.

### App/UI — Dashboard live projections batch C (slice 02, 2026-12-24)

- `DashboardHolder` now owns the staged native/Wasm Dashboard publication: captured athlete scope,
  live history/wellness/plan/calendar reads, effective owner Form, readiness and fitness views,
  season/week/pace projections, and B's `SuggestionsSummaryPublisher` as the only writable-count
  source. Same-athlete and partial failures retain explicit read state; fatal first loads and stale
  athlete generations cannot publish as success.
- `DashboardStateV1` is the versioned bridge DTO for both targets. It keeps nullable canonical
  metres/seconds and timestamps, applied/available plan distinctions, split-coverage knowledge,
  readiness trends, workout kind and structured repeat steps, nullable pace context, and plotted
  versus displayed Form separate. Desktop and Wasm register only the internal refresh command and
  snapshot listener through 00's existing graph/ACL.
- `Dashboard.svelte` consumes that state through the optional `ScreenBridges.dashboard`
  contribution. Its chart uses an explicit unclassified treatment before plan/event pairing is
  available, planned totals include only applied-plan entries, the workout profile uses the wire
  steps, and the B summary count updates the Svelte sidebar badge. The production route remains
  withheld from `availableTabs` until authenticated 01 A1–A3 integration is merged; the fixture
  entry remains the screenshot evidence path.
- The C-focused Rust and adapter gates add 17 Dashboard projection tests (plus the B analysis
  contracts already committed), a real-Dashboard adapter unit case and eight browser flow
  executions over the desktop/web target matrix. The compact Kotlin Dashboard parity exporter is
  still an explicit 02 parity follow-up; no Kotlin storage bytes or generated corpus are claimed.
