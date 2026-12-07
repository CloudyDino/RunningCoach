package com.runningcoach.testing

import kotlin.test.Test

/** The whole matrix against [ReferenceCreateWrite], which exercises the POST-specific rules. */
class CreateWritePathMatrixTest {
    @Test
    fun referenceCreatePassesEveryScenario() = runHarnessTest { WritePathMatrix(ReferenceCreateWrite()).runAll() }
}
