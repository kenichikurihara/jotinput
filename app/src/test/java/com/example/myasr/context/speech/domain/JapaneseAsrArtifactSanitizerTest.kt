package com.example.myasr.context.speech.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class JapaneseAsrArtifactSanitizerTest {

    @Test
    fun `strips full-utterance ReazonSpeech TV-caption outer bracket wrappers`() {
        assertEquals(
            "論理的な思考力を養うための研修プログラムを受講しました",
            JapaneseAsrArtifactSanitizer.sanitize("〈論理的な思考力を養うための研修プログラムを受講しました〉")
        )
        assertEquals(
            "新商品の発表会を実施します",
            JapaneseAsrArtifactSanitizer.sanitize("《新商品の発表会を実施します》")
        )
        assertEquals(
            "本日のニュースをお伝えします",
            JapaneseAsrArtifactSanitizer.sanitize("［本日のニュースをお伝えします］")
        )
        assertEquals(
            "二重ラッパーを除去",
            JapaneseAsrArtifactSanitizer.sanitize("《〈二重ラッパーを除去〉》")
        )
    }

    @Test
    fun `strips stray unpaired TV-caption boundary brackets`() {
        assertEquals(
            "長時間のプレッシャーからようやく解放されて安堵しました",
            JapaneseAsrArtifactSanitizer.sanitize("《長時間のプレッシャーからようやく解放されて安堵しました")
        )
        assertEquals(
            "深夜に及ぶ集中的な労使協議の末に賃上げ条件が妥結しました",
            JapaneseAsrArtifactSanitizer.sanitize("〈深夜に及ぶ集中的な労使協議の末に賃上げ条件が妥結しました")
        )
        assertEquals(
            "久しぶりに日記帳を開いて今日の出来事を短く記録しました",
            JapaneseAsrArtifactSanitizer.sanitize("久しぶりに日記帳を開いて今日の出来事を短く記録しました］")
        )
        assertEquals("末尾の括弧を除去", JapaneseAsrArtifactSanitizer.sanitize("末尾の括弧を除去》"))
        assertEquals("末尾の山括弧を除去", JapaneseAsrArtifactSanitizer.sanitize("末尾の山括弧を除去〉"))
        assertEquals("先頭の角括弧を除去", JapaneseAsrArtifactSanitizer.sanitize("［先頭の角括弧を除去"))
    }

    @Test
    fun `preserves standard Japanese quotes and inner paired title brackets`() {
        val standardQuotes = listOf(
            "彼は「明日行きます」と言った",
            "『吾輩は猫である』を読んだ",
            "詳細は（添付資料）をご確認ください",
            "API(REST)の仕様です",
            "映画《君の名は。》を観ました"
        )
        for (text in standardQuotes) {
            assertEquals("Must preserve '$text'", text, JapaneseAsrArtifactSanitizer.sanitize(text))
        }
        assertEquals("", JapaneseAsrArtifactSanitizer.sanitize(""))
        assertEquals("   ", JapaneseAsrArtifactSanitizer.sanitize("   "))
    }

    @Test
    fun `ContextAwareProcessor sanitizes outer brackets end-to-end`() {
        val processor = ContextAwareProcessor()
        val result = processor.process(
            rawText = "〈論理的な思考力を養うための研修プログラムを受講しました〉",
            contextBefore = "",
            entries = emptyList(),
            formatPunctuation = false
        )
        assertEquals("論理的な思考力を養うための研修プログラムを受講しました", result)
    }
}
