package com.github.yeicor.dockerdroid

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticCheckTest {
    @Test
    fun classifiesWarningsSeparatelyFromFailures() {
        val warning = DiagnosticCheck(
            name = "PID/IPC namespace isolation",
            ok = false,
            detail = "Stock kernel limitation",
            fix = "Workaround applied",
            severity = "warn",
        )
        assertTrue(warning.isWarning)
        assertFalse(warning.isFailure)

        val failure = DiagnosticCheck(
            name = "Bridge networking",
            ok = false,
            detail = "Not reachable",
            fix = "Restart engine",
        )
        assertFalse(failure.isWarning)
        assertTrue(failure.isFailure)

        val ok = DiagnosticCheck(
            name = "Storage driver",
            ok = true,
            detail = "overlay2",
            fix = "",
        )
        assertFalse(ok.isWarning)
        assertFalse(ok.isFailure)
    }
}
