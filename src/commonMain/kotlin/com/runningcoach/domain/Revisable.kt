package com.runningcoach.domain

/**
 * Whether an Away card's revision of the analysed plan can be written, else why not ([reason], which its advisory card
 * states): a revision is written only for the athlete's applied plan, built here (its record's origin GENERATED), whose
 * record names that athlete and the owner (SPEC AC 61, 75).
 */
enum class Revisable(
    val reason: String?,
) {
    YES(null),
    NOT_BUILT_HERE("the plan was not built in RunningCoach, so RunningCoach does not revise it"),
    NOT_APPLIED("this plan is not the athlete's applied plan, so RunningCoach does not revise it; analyse the applied plan"),
    OTHER_ATHLETE("this plan was built for another athlete, so RunningCoach does not revise it for this one"),
}
