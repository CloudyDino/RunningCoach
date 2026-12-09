package com.runningcoach.app

/**
 * The write recoveries a platform gives a session's services. A null one means the platform restores on failure instead
 * of journalling (the desktop); a platform that can lose a write in flight (the browser, a future phone app) gives every
 * one, and its services then refuse any write they could not recover.
 */
data class WriteRecoveries(
    val move: MoveRecovery? = null,
    val delete: WorkoutDeleteRecovery? = null,
    val loose: LooseEditRecovery? = null,
    val planWrite: PlanWriteRecovery? = null,
    val accept: AcceptRecovery? = null,
    val acceptBatch: AcceptBatchRecovery? = null,
    val threshold: ThresholdRecovery? = null,
    val planDetails: PlanDetailsRecovery? = null,
    val spanCreate: SpanCreateRecovery? = null,
    val spanChange: SpanChangeRecovery? = null,
) {
    /** The recoveries not given, by name: none for a platform that journals every write. */
    fun absent(): List<String> =
        listOf(
            "move" to move,
            "delete" to delete,
            "loose" to loose,
            "planWrite" to planWrite,
            "accept" to accept,
            "acceptBatch" to acceptBatch,
            "threshold" to threshold,
            "planDetails" to planDetails,
            "spanCreate" to spanCreate,
            "spanChange" to spanChange,
        ).filter { it.second == null }.map { it.first }
}

/**
 * Everything one connected [session] shares across its screens, built once per session the same way on every platform:
 * each write service with the platform's [recoveries], and the [events] by which a change made on one screen reaches the
 * others. A recovery left out falls back to the platform's default: none on the desktop, one that refuses every write
 * in the browser, so a browser graph missing one can never send a write it could not recover; the loose-edit and
 * plan-details services refuse to be built without theirs there. The services hold no state of their own, so the
 * screens share them.
 */
class SessionGraph internal constructor(
    val session: AppSession,
    val recoveries: WriteRecoveries,
    planWriteMatching: PlanWriteMatching,
) {
    constructor(session: AppSession, recoveries: WriteRecoveries) : this(session, recoveries, SafePlanWriteMatching)

    val events = AppEvents()
    val analysis = AnalysisService(session)
    val moves = MoveService(session, recoveries.move ?: defaultMoveRecovery())
    val deletes = WorkoutDeleteService(session, recoveries.delete ?: defaultWorkoutDeleteRecovery())
    val looseEdits = CalendarWorkoutEditService(session, analysis, recoveries.loose)
    val planWriter = PlanWriter(session, VerificationRunner(session), recoveries.planWrite ?: defaultPlanWriteRecovery(), planWriteMatching)
    val revisions = RevisionService(session, planWriter)
    val accept = AcceptService(session, VerificationRunner(session), recoveries.accept ?: defaultAcceptRecovery(), recoveries.acceptBatch)
    val threshold = ThresholdWriter(session, recoveries.threshold ?: defaultThresholdRecovery())
    val planDetails = PlanDetailsWriter(session, recoveries.planDetails)
    val availability =
        AvailabilityService(
            session,
            recoveries.spanCreate ?: defaultSpanCreateRecovery(),
            recoveries.spanChange ?: defaultSpanChangeRecovery(),
        )
}
