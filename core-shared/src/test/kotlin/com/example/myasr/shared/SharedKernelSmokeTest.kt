package com.example.myasr.shared

import com.example.myasr.shared.domain.InputLanguage
import com.example.myasr.shared.domain.Judgement
import com.example.myasr.shared.domain.JudgementResult
import com.example.myasr.shared.domain.Specification
import com.example.myasr.shared.domain.VocabularyItem
import com.example.myasr.shared.domain.VocabularyPriority
import com.example.myasr.shared.event.DomainEventBus
import com.example.myasr.shared.event.UserDictionaryChangedEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedKernelSmokeTest {
    @Test
    fun `DomainEventBus publishes and delivers UserDictionaryChangedEvent cleanly`() {
        val bus = DomainEventBus()
        var received: List<VocabularyItem> = emptyList()
        val unsubscribe = bus.subscribe<UserDictionaryChangedEvent> { event ->
            received = event.activeItems
        }
        try {
            val item = VocabularyItem(
                id = "item-1",
                word = "JotInput",
                reading = "じょっといんぷっと",
                priority = VocabularyPriority.HIGH,
                isEnabled = true,
                language = InputLanguage.ENGLISH
            )
            bus.publish(UserDictionaryChangedEvent(listOf(item)))
            assertEquals(1, received.size)
            assertEquals("JotInput", received.first().word)
        } finally {
            unsubscribe()
        }
    }

    @Test
    fun `Judgement and Specification contracts compose deterministically`() {
        val nonBlank = Specification<String> { it.isNotBlank() }
        val shortEnough = Specification<String> { it.length <= 10 }
        val valid = nonBlank and shortEnough
        assertTrue(valid.isSatisfiedBy("JotInput"))
        assertFalse(valid.isSatisfiedBy("   "))

        val judgement = Judgement<String, JudgementResult<Boolean>> { input ->
            JudgementResult(valid.isSatisfiedBy(input), "length_check")
        }
        val verdict = judgement.judge("ok")
        assertTrue(verdict.decision)
        assertEquals("length_check", verdict.reason)
    }
}
