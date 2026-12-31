package com.example.myasr.context.speech.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnglishItnNormalizerTest {

    @Test
    fun `converts spoken currency forms while preserving prose dollar nouns`() {
        assertEquals("$50", EnglishItnNormalizer.normalize("dollar fifty"))
        assertEquals("$1,450.75", EnglishItnNormalizer.normalize("dollar one thousand four hundred and fifty point seven five"))
        assertEquals("$2.5 million", EnglishItnNormalizer.normalize("dollar two point five million"))
        assertEquals("$0.15", EnglishItnNormalizer.normalize("dollar zero point one five"))
        assertEquals("$12,000", EnglishItnNormalizer.normalize("dollar twelve thousand"))
        assertEquals("We paid $50 for lunch", EnglishItnNormalizer.normalize("We paid fifty dollars for lunch"))
        assertEquals("The rate is 152 yen per US dollar", EnglishItnNormalizer.normalize("The rate is one hundred and fifty two yen per US dollar"))
        assertEquals("I found a dollar on the floor", EnglishItnNormalizer.normalize("I found a dollar on the floor"))
    }

    @Test
    fun `converts spoken clock times without mutating o'clock expressions`() {
        assertEquals("8:00 AM", EnglishItnNormalizer.normalize("eight zero zero AM"))
        assertEquals("9:00 PM", EnglishItnNormalizer.normalize("nine zero zero PM"))
        assertEquals("8:05 AM", EnglishItnNormalizer.normalize("eight oh five AM"))
        assertEquals("From 2:00 PM to 3:30 PM", EnglishItnNormalizer.normalize("From two zero zero PM to three thirty PM"))
        assertEquals("Arrive before seven o'clock", EnglishItnNormalizer.normalize("Arrive before seven o'clock"))
    }

    @Test
    fun `converts dates and capitalizes months while guarding modal may`() {
        assertEquals("Deadline is November 30th, 2026", EnglishItnNormalizer.normalize("Deadline is november thirtieth, twenty twenty six"))
        assertEquals("Founded on September 15th, 1998", EnglishItnNormalizer.normalize("Founded on september fifteenth, nineteen hundred ninety eight"))
        assertEquals("Ending in December 2027", EnglishItnNormalizer.normalize("Ending in december twenty twenty seven"))
        assertEquals("By Friday, October 23rd", EnglishItnNormalizer.normalize("By Friday, october twenty third"))
        assertEquals("On August 14th", EnglishItnNormalizer.normalize("On august fourteenth"))
        assertEquals("On July 4th", EnglishItnNormalizer.normalize("On july fourth"))
        assertEquals("It may rain tomorrow", EnglishItnNormalizer.normalize("It may rain tomorrow"))
        assertEquals("We ship in May", EnglishItnNormalizer.normalize("We ship in may"))
        assertEquals("See you on May 5th", EnglishItnNormalizer.normalize("See you on may fifth"))
    }

    @Test
    fun `converts percentages negatives decimals ranges ids ordinals and unit cardinals`() {
        assertEquals("20% off", EnglishItnNormalizer.normalize("twenty per cent off"))
        assertEquals("99.99% uptime", EnglishItnNormalizer.normalize("ninety nine point nine nine percent uptime"))
        assertEquals("93.3% accuracy", EnglishItnNormalizer.normalize("ninety three point three percent accuracy"))
        assertEquals("-5 degrees Celsius", EnglishItnNormalizer.normalize("minus five degrees Celsius"))
        assertEquals("Factor of 0.045 on 2 CPU cores", EnglishItnNormalizer.normalize("Factor of zero point zero four five on two CPU cores"))
        assertEquals("4.5 kilograms or 10 pounds", EnglishItnNormalizer.normalize("four point five kilograms or ten pounds"))
        assertEquals("From 0 to 60 miles per hour in 3.8 seconds", EnglishItnNormalizer.normalize("From zero to sixty miles per hour in three point eight seconds"))
        assertEquals("Account number 849201", EnglishItnNormalizer.normalize("Account number eight hundred forty nine thousand two hundred one"))
        assertEquals("We collected 10,000 samples", EnglishItnNormalizer.normalize("We collected ten thousand samples"))
        assertEquals("10th anniversary", EnglishItnNormalizer.normalize("tenth anniversary"))
        assertEquals("21st century", EnglishItnNormalizer.normalize("twenty first century"))
    }

    @Test
    fun `preserves natural prose idioms without spurious digit conversion`() {
        assertEquals("That was one of the best books", EnglishItnNormalizer.normalize("That was one of the best books"))
        assertEquals("Wait a second", EnglishItnNormalizer.normalize("Wait a second"))
        assertEquals("A two stage pipeline", EnglishItnNormalizer.normalize("A two stage pipeline"))
        assertEquals("Zero memory leaks", EnglishItnNormalizer.normalize("zero memory leaks"))
        assertEquals("First of all", EnglishItnNormalizer.normalize("first of all"))
        assertEquals("Twenty open issues", EnglishItnNormalizer.normalize("twenty open issues"))
    }

    @Test
    fun `restores terminal punctuation and sentence capitalization only when isFinal is true`() {
        assertEquals(
            "What time does the call begin",
            EnglishItnNormalizer.normalize("what time does the call begin", contextBefore = "", applyItn = true, isFinal = false)
        )
        assertEquals(
            "What time does the call begin?",
            EnglishItnNormalizer.normalize("what time does the call begin", contextBefore = "", applyItn = true, isFinal = true)
        )
        assertEquals(
            "Oh, by the way, did you receive the package?",
            EnglishItnNormalizer.normalize("Oh, by the way, did you receive the package", isFinal = true)
        )
        assertEquals(
            "Who is responsible for the cluster?",
            EnglishItnNormalizer.normalize("who is responsible for the cluster,", isFinal = true)
        )
        assertEquals(
            "Don't worry about it.",
            EnglishItnNormalizer.normalize("Don't worry about it", isFinal = true)
        )
        assertEquals(
            "Have a wonderful weekend with your family.",
            EnglishItnNormalizer.normalize("Have a wonderful weekend with your family", isFinal = true)
        )
        assertEquals(
            "What a great idea.",
            EnglishItnNormalizer.normalize("What a great idea", isFinal = true)
        )
        assertTrue(EnglishItnNormalizer.isInterrogative("Wait, can you help me"))
        assertFalse(EnglishItnNormalizer.isInterrogative("Don't forget tomorrow's meeting"))
    }

    @Test
    fun `normalizer is strictly idempotent and preserves leading boundary space`() {
        val samples = listOf(
            "the total invoice came to dollar one thousand four hundred and fifty point seven five including tax",
            "the meeting is scheduled from two zero zero PM to three thirty PM on august fourteenth",
            "oh, by the way, did you receive the package from Amazon this morning",
            "we achieved ninety nine point nine nine percent uptime over 90 days",
            "wait, isn't it great",
            "hello"
        )
        for (sample in samples) {
            val onceFinal = EnglishItnNormalizer.normalize(sample, contextBefore = "", applyItn = true, isFinal = true)
            val twiceFinal = EnglishItnNormalizer.normalize(onceFinal, contextBefore = "", applyItn = true, isFinal = true)
            assertEquals("Expected idempotency for '$sample'", onceFinal, twiceFinal)

            val oncePartial = EnglishItnNormalizer.normalize(sample, contextBefore = "", applyItn = true, isFinal = false)
            val twicePartial = EnglishItnNormalizer.normalize(oncePartial, contextBefore = "", applyItn = true, isFinal = false)
            assertEquals("Expected partial idempotency for '$sample'", oncePartial, twicePartial)
        }

        assertEquals(
            " We collected 10,000 samples.",
            EnglishVoicePostProcessor.format("we collected ten thousand samples", contextBefore = "Done.", isFinal = true)
        )
    }
}
