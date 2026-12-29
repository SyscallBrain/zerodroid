package pt.tiago.zerodroid.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAlivePolicyTest {
    @Test fun holdsWhileTurnRunning() = assertTrue(shouldHoldForeground(setOf("s1"), 0))
    @Test fun holdsWhileApprovalPending() = assertTrue(shouldHoldForeground(emptySet(), 1))
    @Test fun holdsWhileQuestionPending() = assertTrue(shouldHoldForeground(emptySet(), 0, pendingQuestions = 1))
    @Test fun releasesWhenIdle() = assertFalse(shouldHoldForeground(emptySet(), 0))

    @Test
    fun ongoingTextCases() {
        assertEquals("researcher is working…", ongoingText(listOf("researcher")))
        assertEquals("researcher and coder are working…", ongoingText(listOf("researcher", "coder")))
        assertEquals("3 agents are working…", ongoingText(listOf("a", "b", "c")))
    }

    @Test fun noUpdateWhenNothingInFlight() = assertNull(ongoingUpdate(emptyList(), 0))
    @Test fun approvalOnlyUpdate() = assertEquals("Waiting for your approval…", ongoingUpdate(emptyList(), 1))
    @Test fun questionOnlyUpdate() = assertEquals("Waiting for your answer…", ongoingUpdate(emptyList(), 0, pendingQuestions = 1))
    @Test fun runningUpdate() = assertEquals("coder is working…", ongoingUpdate(listOf("coder"), 0))
}
