package com.example.myasr.privacy

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Automated static privacy & logging regression guard (enforced in CI via `./gradlew testDebugUnitTest`).
 *
 * Ensures:
 * 1. No production Kotlin code logs user-typed strings, surrounding editor text, ASR transcripts,
 *    pressed key labels, or hotword contents to Android Logcat or stdout.
 * 2. Any hardcoded startup verification logs in MainActivity are strictly gated by `BuildConfig.DEBUG`.
 * 3. Release R8 configuration strips `Log.v` and `Log.d`.
 * 4. `AndroidManifest.xml` disables cloud backup (`android:allowBackup="false"`).
 * 5. `VoiceInputMethodService` enforces `ImePrivacyDecisionModel`.
 */
class LoggingPrivacyAuditTest {

    private fun resolveRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "app/src/main/java").isDirectory && File(dir, "app/proguard-rules.pro").isFile) {
                return dir
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("Cannot locate repository root from ${System.getProperty("user.dir")}")
    }

    private fun stripDebugBuildBlocks(source: String): String {
        val marker = "if (BuildConfig.DEBUG"
        val sb = StringBuilder()
        var idx = 0
        while (idx < source.length) {
            val found = source.indexOf(marker, idx)
            if (found < 0) {
                sb.append(source, idx, source.length)
                break
            }
            sb.append(source, idx, found)
            val openBrace = source.indexOf('{', found)
            if (openBrace < 0) {
                sb.append(source, found, source.length)
                break
            }
            var depth = 0
            var pos = openBrace
            while (pos < source.length) {
                val ch = source[pos]
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        pos++
                        break
                    }
                }
                pos++
            }
            idx = pos
        }
        return sb.toString()
    }

    private data class LogCall(
        val lineNumber: Int,
        val callText: String
    )

    private fun extractLogCalls(source: String): List<LogCall> {
        val calls = mutableListOf<LogCall>()
        val triggerRegex = Regex("""\b(?:Log\.(?:v|d|i|w|e|wtf)|println)\s*\(""")
        for (match in triggerRegex.findAll(source)) {
            val startIdx = match.range.first
            val openParenIdx = match.range.last
            var depth = 0
            var pos = openParenIdx
            var inString = false
            var escaped = false
            while (pos < source.length) {
                val ch = source[pos]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '(' -> depth++
                        ')' -> {
                            depth--
                            if (depth == 0) {
                                pos++
                                break
                            }
                        }
                    }
                }
                pos++
            }
            val lineNumber = source.substring(0, startIdx).count { it == '\n' } + 1
            calls.add(LogCall(lineNumber, source.substring(startIdx, pos)))
        }
        return calls
    }

    private fun extractInterpolations(callText: String): List<String> {
        val exprs = mutableListOf<String>()
        // Match ${...}
        val bracedRegex = Regex("""\$\{([^}]+)\}""")
        for (m in bracedRegex.findAll(callText)) {
            exprs.add(m.groupValues[1].trim())
        }
        // Remove ${...} before matching simple $ident
        val withoutBraced = bracedRegex.replace(callText, "")
        val bareRegex = Regex("""\$([A-Za-z_][A-Za-z0-9_]*)""")
        for (m in bareRegex.findAll(withoutBraced)) {
            exprs.add(m.groupValues[1].trim())
        }
        return exprs
    }

    @Test
    fun `production Kotlin logs never interpolate user input strings or editor context`() {
        val repoRoot = resolveRepoRoot()
        val mainJavaDir = File(repoRoot, "app/src/main/java")
        val ktFiles = mainJavaDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.absolutePath }
            .toList()
        assertTrue("Expected Kotlin source files under ${mainJavaDir.absolutePath}", ktFiles.isNotEmpty())

        val alwaysForbiddenIdentifiers = setOf(
            "rawWord",
            "rawText",
            "precedingContext",
            "contextBefore",
            "textBefore",
            "originalSurface",
            "correctedSurface",
            "singleLabel",
            "kanaIndex",
            "committedText",
            "committedSurface",
            "composingText",
            "clipText",
            "displayList",
            "cands",
            "ch",
            "hotwords"
        )
        val resultSensitiveFiles = setOf(
            "ContextAwareProcessor.kt",
            "DictionaryPostProcessor.kt",
            "HotwordsGenerator.kt"
        )
        val safeMetadataExprRegex = Regex(
            """^(?:[A-Za-z_][A-Za-z0-9_]*\.)?(?:length|size|category|isEmpty\(\)|isNotEmpty\(\)|isBlank\(\)|isNotBlank\(\))$"""
        )

        val violations = mutableListOf<String>()
        for (file in ktFiles) {
            val rawSource = file.readText(Charsets.UTF_8)
            val auditedSource = if (file.name == "MainActivity.kt") {
                stripDebugBuildBlocks(rawSource)
            } else {
                rawSource
            }
            val forbiddenForFile = if (file.name in resultSensitiveFiles) {
                alwaysForbiddenIdentifiers + "result"
            } else {
                alwaysForbiddenIdentifiers
            }

            for (call in extractLogCalls(auditedSource)) {
                for (expr in extractInterpolations(call.callText)) {
                    if (safeMetadataExprRegex.matches(expr)) {
                        continue
                    }
                    val tokens = Regex("""\b[A-Za-z_][A-Za-z0-9_]*\b""").findAll(expr).map { it.value }.toSet()
                    val hit = tokens.intersect(forbiddenForFile)
                    if (hit.isNotEmpty()) {
                        val rel = file.relativeTo(repoRoot).path
                        violations.add("$rel:${call.lineNumber} interpolates $hit in `${call.callText.replace('\n', ' ')}`")
                    }
                }
            }
        }

        assertTrue(
            "User input / context Logcat privacy violations detected:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun `MainActivity gates hardcoded verification logs behind BuildConfig DEBUG`() {
        val repoRoot = resolveRepoRoot()
        val mainActivity = File(repoRoot, "app/src/main/java/com/example/myasr/MainActivity.kt").readText(Charsets.UTF_8)
        assertTrue(
            "MainActivity startup SLM verification logs must be gated by BuildConfig.DEBUG",
            Regex("""if\s*\(\s*BuildConfig\.DEBUG\s*&&[\s\S]{0,600}ON-DEVICE SLM VERIFICATION""").containsMatchIn(mainActivity)
        )
        assertTrue(
            "MainActivity KanaKanjiOnDevice verification logs must be gated by BuildConfig.DEBUG",
            Regex("""if\s*\(\s*BuildConfig\.DEBUG\s*\)\s*\{[\s\S]{0,600}ON-DEVICE VERIFY""").containsMatchIn(mainActivity)
        )
    }

    @Test
    fun `proguard strips Log v and Log d in Release builds and manifest disables backup`() {
        val repoRoot = resolveRepoRoot()
        val proguard = File(repoRoot, "app/proguard-rules.pro").readText(Charsets.UTF_8)
        assertTrue(
            "proguard-rules.pro must strip android.util.Log.v/d via -assumenosideeffects",
            proguard.contains("-assumenosideeffects class android.util.Log") &&
                proguard.contains("public static int v(...);") &&
                proguard.contains("public static int d(...);")
        )

        val manifest = File(repoRoot, "app/src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue(
            "AndroidManifest.xml must keep android:allowBackup=\"false\"",
            manifest.contains("android:allowBackup=\"false\"")
        )
    }

    @Test
    fun `VoiceInputMethodService enforces ImePrivacyDecisionModel`() {
        val repoRoot = resolveRepoRoot()
        val ims = File(repoRoot, "app/src/main/java/com/example/myasr/VoiceInputMethodService.kt").readText(Charsets.UTF_8)
        assertTrue("VoiceInputMethodService must reference ImePrivacyDecisionModel", ims.contains("ImePrivacyDecisionModel"))
        assertTrue("VoiceInputMethodService must use currentLearningPrivacyDecision", ims.contains("currentLearningPrivacyDecision"))
        assertTrue("VoiceInputMethodService must configure allowVoiceCorrectionAnchors", ims.contains("allowVoiceCorrectionAnchors"))
        assertTrue("VoiceInputMethodService must gate suggestions with allowCandidateSuggestions", ims.contains("allowCandidateSuggestions"))
        assertTrue("VoiceInputMethodService must gate voice dictation with allowVoiceDictation", ims.contains("allowVoiceDictation"))
        assertTrue("VoiceInputMethodService must isolate SLM with allowSlmContextProcessing", ims.contains("allowSlmContextProcessing"))
    }

    @Test
    fun `AndroidManifest and FileProvider enforce cleartext blocking, Android 12+ backup exclusions, and internal-only update paths`() {
        val repoRoot = resolveRepoRoot()
        val manifest = File(repoRoot, "app/src/main/AndroidManifest.xml").readText(Charsets.UTF_8)
        assertTrue("AndroidManifest must set android:usesCleartextTraffic=\"false\"", manifest.contains("android:usesCleartextTraffic=\"false\""))
        assertTrue("AndroidManifest must configure networkSecurityConfig", manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))
        assertTrue("AndroidManifest must configure dataExtractionRules", manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""))
        assertTrue("AndroidManifest must configure fullBackupContent", manifest.contains("android:fullBackupContent=\"@xml/backup_rules\""))

        val filePaths = File(repoRoot, "app/src/main/res/xml/file_paths.xml").readText(Charsets.UTF_8)
        assertTrue("file_paths.xml must not expose external-files-path for update APKs", !filePaths.contains("<external-files-path"))
        assertTrue("file_paths.xml must include internal <files-path", filePaths.contains("<files-path"))
    }

    @Test
    fun `setup_native_deps pins llama_cpp to explicit commit SHA and MainActivity gates benchmark intents`() {
        val repoRoot = resolveRepoRoot()
        val setupScript = File(repoRoot, "tools/setup_native_deps.sh").readText(Charsets.UTF_8)
        assertTrue(
            "tools/setup_native_deps.sh must pin LLAMA_CPP_COMMIT to a 40-char hex SHA",
            Regex("""LLAMA_CPP_COMMIT="[0-9a-f]{40}"""").containsMatchIn(setupScript)
        )
        assertTrue(
            "tools/setup_native_deps.sh must not perform unpinned git clone of llama.cpp",
            !setupScript.contains("git clone --depth 1 https://github.com/ggml-org/llama.cpp.git")
        )

        val mainActivity = File(repoRoot, "app/src/main/java/com/example/myasr/MainActivity.kt").readText(Charsets.UTF_8)
        assertTrue(
            "MainActivity.checkBenchmarkIntent must gate execution on BuildConfig.DEBUG",
            Regex("""fun\s+checkBenchmarkIntent\([^)]*\)\s*\{\s*if\s*\(\s*!BuildConfig\.DEBUG\s*\)\s*return""").containsMatchIn(mainActivity)
        )
        assertTrue(
            "MainActivity.handleAppUpdateInstallIntent must verify isTrustedInstallTrigger",
            mainActivity.contains("isTrustedInstallTrigger(intent)")
        )
    }
}
