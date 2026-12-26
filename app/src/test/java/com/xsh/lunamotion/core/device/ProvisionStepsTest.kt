// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.core.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for P1 step indicator state invariants. */
class ProvisionStepsTest {
    @Test
    fun `FR-002 已完成步骤均为Done当前步骤为Active其余Pending`() {
        val step1 = ProvisionSteps.atStep(ProvisionSteps.STEP_SCAN)
        assertEquals(
            listOf(StepState.Active, StepState.Pending, StepState.Pending, StepState.Pending, StepState.Pending),
            states(step1),
        )
        assertTrue(step1.connecting)

        val step4SkippedConfirm = ProvisionSteps.atStep(ProvisionSteps.STEP_WIFI)
        assertEquals(
            listOf(StepState.Done, StepState.Done, StepState.Done, StepState.Active, StepState.Pending),
            states(step4SkippedConfirm),
        )

        val step5 = ProvisionSteps.atStep(ProvisionSteps.STEP_TCP)
        assertEquals(
            listOf(StepState.Done, StepState.Done, StepState.Done, StepState.Done, StepState.Active),
            states(step5),
        )

        val completed = ProvisionSteps.completed()
        assertEquals(List(STEP_COUNT) { StepState.Done }, states(completed))
        assertFalse(completed.connecting)
        assertNull(completed.errorKey)
    }

    private fun states(steps: ProvisionSteps): List<StepState> =
        listOf(steps.s1, steps.s2, steps.s3, steps.s4, steps.s5)

    private companion object {
        const val STEP_COUNT = 5
    }
}
