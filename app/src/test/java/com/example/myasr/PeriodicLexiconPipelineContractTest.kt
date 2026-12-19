package com.example.myasr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PeriodicLexiconPipelineContractTest {

    private fun resolveRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null &&
            !(File(dir, ".github/workflows/periodic-lexicon-update.yml").isFile &&
                File(dir, "app/build.gradle.kts").isFile)
        ) {
            dir = dir.parentFile
        }
        return dir ?: error("Cannot resolve repository root from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `periodic-lexicon-update workflow enforces strict corpora, read-only cache, shared setup action, and valid tests`() {
        val repoRoot = resolveRepoRoot()
        val workflowFile = File(repoRoot, ".github/workflows/periodic-lexicon-update.yml")
        val yml = workflowFile.readText()

        assertTrue(
            "periodic-lexicon-update.yml must restore tools/llama_cpp_src with read-only actions/cache/restore@v4",
            yml.contains("uses: actions/cache/restore@v4") &&
                yml.contains("path: tools/llama_cpp_src") &&
                yml.contains("key: llama-cpp-")
        )
        assertFalse(
            "periodic-lexicon-update.yml must never use read-write actions/cache@ for llama-cpp- cache",
            Regex("""uses:\s*actions/cache@""").containsMatchIn(yml)
        )
        assertTrue(
            "periodic-lexicon-update.yml must run fetch_english_upstream_corpora.py --strict",
            yml.contains("python3 tools/fetch_english_upstream_corpora.py --strict")
        )
        assertTrue(
            "periodic-lexicon-update.yml must run build_english_case_model.py --strict",
            yml.contains("python3 tools/build_english_case_model.py --strict")
        )
        assertTrue(
            "periodic-lexicon-update.yml must run audit_english_lexicon_diff.py",
            yml.contains("python3 tools/audit_english_lexicon_diff.py")
        )
        assertTrue(
            "periodic-lexicon-update.yml must reuse ./.github/actions/setup-android-build with with-native: false",
            yml.contains("uses: ./.github/actions/setup-android-build") &&
                yml.contains("with-native: false")
        )

        val testMatches = Regex("""--tests\s+"([^"]+)"""").findAll(yml).map { it.groupValues[1] }.toList()
        assertTrue("Expected focused --tests arguments in periodic-lexicon-update.yml", testMatches.isNotEmpty())
        assertTrue(
            "periodic-lexicon-update.yml must include PeriodicLexiconPipelineContractTest",
            "com.example.myasr.PeriodicLexiconPipelineContractTest" in testMatches
        )
        testMatches.forEach { fqcn ->
            val relPath = "app/src/test/java/${fqcn.replace('.', '/')}.kt"
            assertTrue(
                "Test class '$fqcn' referenced in periodic-lexicon-update.yml does not exist at $relPath",
                File(repoRoot, relPath).isFile
            )
        }
    }

    @Test
    fun `python lexicon pipeline offline unit tests pass`() {
        val repoRoot = resolveRepoRoot()
        val process = ProcessBuilder("python3", "tools/test_english_lexicon_pipeline.py")
            .directory(repoRoot)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val exitCode = process.waitFor()
        assertEquals(
            "tools/test_english_lexicon_pipeline.py failed (exit=$exitCode):\n$output",
            0,
            exitCode
        )
    }

    @Test
    fun `periodic-lexicon-update workflow packages assets and publishes lexicon prereleases safely`() {
        val repoRoot = resolveRepoRoot()
        val yml = File(repoRoot, ".github/workflows/periodic-lexicon-update.yml").readText()

        assertTrue(
            "periodic-lexicon-update.yml must invoke python3 tools/package_lexicon_release.py",
            yml.contains("python3 tools/package_lexicon_release.py")
        )
        assertTrue(
            "periodic-lexicon-update.yml must publish rolling tag lexicon-latest",
            yml.contains("lexicon-latest")
        )
        assertTrue(
            "periodic-lexicon-update.yml must compute monthly UTC snapshot tag lexicon-\$(date -u +%Y.%m)",
            yml.contains("lexicon-\$(date -u +%Y.%m)")
        )
        assertTrue(
            "periodic-lexicon-update.yml must publish releases with --prerelease and --latest=false to protect /releases/latest",
            yml.contains("--prerelease") && yml.contains("--latest=false")
        )
        assertTrue(
            "periodic-lexicon-update.yml must upload lexicon-metadata.json and SHA256SUMS.txt",
            yml.contains("lexicon-metadata.json") && yml.contains("SHA256SUMS.txt")
        )
        assertTrue(
            "periodic-lexicon-update.yml must guard release publishing on dry_run != 'true' and github.ref == 'refs/heads/main'",
            yml.contains("github.event.inputs.dry_run != 'true' && github.ref == 'refs/heads/main'")
        )
        assertTrue(
            "periodic-lexicon-update.yml must expose force_publish input",
            yml.contains("force_publish:")
        )
        assertTrue(
            "periodic-lexicon-update.yml must skip unchanged releases via --check-diff-against-latest",
            yml.contains("--check-diff-against-latest") &&
                yml.contains("steps.release_gate.outputs.should_publish == 'true'")
        )
        assertFalse(
            "periodic-lexicon-update.yml must never touch main-head tag",
            yml.contains("main-head")
        )
        assertFalse(
            "periodic-lexicon-update.yml must never trigger or tag v* app releases",
            Regex("""tags:\s*\[?\s*['"]?v\*""").containsMatchIn(yml) ||
                Regex("""git tag\b[^\n]*\bv[0-9*]""").containsMatchIn(yml)
        )
    }
}
