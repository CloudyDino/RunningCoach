package com.runningcoach.app

internal fun testPlanDetailsWriter(session: AppSession): PlanDetailsWriter =
    SessionGraph(session, WriteRecoveries(planDetails = DesktopPlanDetailsRecovery)).planDetails
