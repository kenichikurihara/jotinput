package com.example.myasr

import com.example.myasr.context.kanakanji.domain.MmapDictionary
import com.example.myasr.context.kanakanji.infrastructure.MmapDictionaryCompiler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.GZIPInputStream

class JpLexiconCalibrationContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null &&
            !(File(dir, ".github/workflows/publish-jp-lexicon-release.yml").isFile &&
                File(dir, "tools/calibrate_mozc_dict_with_llm.py").isFile)
        ) {
            dir = dir.parentFile
        }
        return dir ?: error("Cannot resolve repository root from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `python LLM lexicon calibration and license isolation unit tests pass`() {
        val repoRoot = resolveRepoRoot()
        val process = ProcessBuilder("python3", "tools/test_llm_lexicon_calibration.py")
            .directory(repoRoot)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
        val exitCode = process.waitFor()
        assertEquals(
            "tools/test_llm_lexicon_calibration.py failed (exit=$exitCode):\n$output",
            0,
            exitCode
        )
    }

    @Test
    fun `cross-language python calibrated MYASRDIC v1 binaries load in Kotlin MmapDictionary with isolated channels`() {
        val repoRoot = resolveRepoRoot()
        val workDir = tempFolder.newFolder("cross_lang_cal")
        val anchorTsv = File(workDir, "mozc_anchor.tsv")
        val sudaTsv = File(workDir, "sudachi_unweighted.tsv")
        val jawikiTsv = File(workDir, "jawiki.tsv")
        val anchorScores = File(workDir, "scores_mozc_general.tsv")
        val sudaScores = File(workDir, "scores_sudachidict.tsv")
        val jawikiScores = File(workDir, "scores_jawiki.tsv")
        val calModelFile = File(workDir, "calibration_model.json")
        val jpBuildDir = File(workDir, "out_jp")
        val jawikiBuildDir = File(workDir, "out_jawiki")

        // 1. Write synthetic Mozc OSS anchors + scores (linearly correlated NLL -> cost)
        anchorTsv.bufferedWriter(Charsets.UTF_8).use { dw ->
            anchorScores.bufferedWriter(Charsets.UTF_8).use { sw ->
                for (i in 0 until 80) {
                    val nll = 1.5 + (i / 79.0) * 12.0
                    val cost = (3300 + 460 * nll).toInt()
                    val surf = "基準語$i"
                    dw.write("きじゅん$i\t1851\t1851\t$cost\t$surf\n")
                    sw.write("$surf\t${"%.4f".format(java.util.Locale.US, nll)}\t1\n")
                }
            }
        }

        // 2. Write synthetic unweighted 2-column Sudachi-like dictionary + scores
        sudaTsv.writeText(
            "しんご\t一般的な新語\n" +
                "しんご\t超レアな専門語\n",
            Charsets.UTF_8
        )
        sudaScores.writeText(
            "一般的な新語\t2.0\t2\n" +
                "超レアな専門語\t12.5\t4\n",
            Charsets.UTF_8
        )

        // 3. Write synthetic jawiki dictionary + isolated scores
        jawikiTsv.writeText(
            "うぃきようご\t1917\t1917\t8800\t有名百科事典語\n" +
                "うぃきようご\t1917\t1917\t8800\tマイナー項目\n",
            Charsets.UTF_8
        )
        jawikiScores.writeText(
            "有名百科事典語\t2.4\t2\n" +
                "マイナー項目\t12.0\t3\n",
            Charsets.UTF_8
        )

        fun runCalibrator(vararg args: String) {
            val cmd = listOf("python3", "tools/calibrate_mozc_dict_with_llm.py") + args.toList()
            val proc = ProcessBuilder(cmd)
                .directory(repoRoot)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader(Charsets.UTF_8).readText()
            val code = proc.waitFor()
            assertEquals("Command failed: ${cmd.joinToString(" ")}\n$out", 0, code)
        }

        // Fit calibrator strictly on Mozc OSS anchor
        runCalibrator(
            "calibrate",
            "--anchor-source-id", "mozc_general",
            "--anchor-input", anchorTsv.absolutePath,
            "--scores", anchorScores.absolutePath,
            "--out-model", calModelFile.absolutePath,
            "--min-bucket-samples", "20"
        )
        assertTrue(calModelFile.isFile)

        // Compile permissive sudachidict and isolated CC BY-SA jawiki separately
        runCalibrator(
            "compile",
            "--source-id", "sudachidict",
            "--input", sudaTsv.absolutePath,
            "--calibration-model", calModelFile.absolutePath,
            "--scores", sudaScores.absolutePath,
            "--anchor-cache", anchorScores.absolutePath,
            "--out-dir", jpBuildDir.absolutePath
        )
        runCalibrator(
            "compile",
            "--source-id", "jawiki",
            "--input", jawikiTsv.absolutePath,
            "--calibration-model", calModelFile.absolutePath,
            "--scores", jawikiScores.absolutePath,
            "--anchor-cache", anchorScores.absolutePath,
            "--out-dir", jawikiBuildDir.absolutePath
        )

        // Install .bin.gz via Kotlin MmapDictionaryCompiler.installPrebuiltBinaryStream
        val installedSuda = File(workDir, "installed/dict_sudachidict.bin")
        val installedWiki = File(workDir, "installed/dict_jawiki.bin")
        GZIPInputStream(File(jpBuildDir, "dict_sudachidict.bin.gz").inputStream()).use { gz ->
            val res = MmapDictionaryCompiler.installPrebuiltBinaryStream(gz, installedSuda)
            assertTrue("Expected install success: ${res.exceptionOrNull()}", res.isSuccess)
            assertEquals(2, res.getOrNull())
        }
        GZIPInputStream(File(jawikiBuildDir, "dict_jawiki.bin.gz").inputStream()).use { gz ->
            val res = MmapDictionaryCompiler.installPrebuiltBinaryStream(gz, installedWiki)
            assertTrue("Expected install success: ${res.exceptionOrNull()}", res.isSuccess)
            assertEquals(2, res.getOrNull())
        }

        // Load in Kotlin MmapDictionary and verify cost ordering & strict zero cross-contamination
        val sudaDict = MmapDictionary.loadFromFile(installedSuda)
        assertNotNull(sudaDict)
        sudaDict!!.use { d ->
            val toks = d.getExactTokens("しんご")
            assertNotNull(toks)
            assertEquals(2, toks!!.size)
            assertEquals("一般的な新語", toks[0].surface)
            assertEquals("超レアな専門語", toks[1].surface)
            assertTrue("Common LLM surface must cost less than rare one", toks[0].cost < toks[1].cost)
            assertNull("Permissive dictionary must never contain jawiki tokens", d.getExactTokens("うぃきようご"))
        }

        val wikiDict = MmapDictionary.loadFromFile(installedWiki)
        assertNotNull(wikiDict)
        wikiDict!!.use { d ->
            val toks = d.getExactTokens("うぃきようご")
            assertNotNull(toks)
            assertEquals(2, toks!!.size)
            assertEquals("有名百科事典語", toks[0].surface)
            assertEquals("マイナー項目", toks[1].surface)
            assertTrue("Common Wikipedia entity must cost less than rare one", toks[0].cost < toks[1].cost)
            assertNull("Isolated jawiki binary must never contain sudachidict tokens", d.getExactTokens("しんご"))
        }

        val wikiLicense = File(jawikiBuildDir, "LICENSE_dict_jawiki.txt").readText(Charsets.UTF_8)
        assertTrue(wikiLicense.contains("CC BY-SA"))
        assertTrue(wikiLicense.contains("Wikipedia"))
    }

    @Test
    fun `publish-jp-lexicon-release workflow isolates channels and preserves releases-latest`() {
        val repoRoot = resolveRepoRoot()
        val yml = File(repoRoot, ".github/workflows/publish-jp-lexicon-release.yml").readText(Charsets.UTF_8)

        assertTrue(yml.contains("tools/calibrate_mozc_dict_with_llm.py"))
        assertTrue(yml.contains("tools/package_jp_lexicon_release.py"))
        assertTrue(yml.contains("hydrate-cache"))
        assertTrue(yml.contains("score_diff_in_ci"))
        assertTrue(yml.contains("fail_on_missing_scores"))
        assertTrue(yml.contains("llama_bigram"))
        assertTrue(yml.contains("lexicon-jp-latest"))
        assertTrue(yml.contains("lexicon-jawiki-latest"))
        assertTrue(yml.contains("jp-lexicon-metadata.json"))
        assertTrue(yml.contains("jawiki-lexicon-metadata.json"))
        assertTrue(yml.contains("--prerelease"))
        assertTrue(yml.contains("--latest=false"))
        assertTrue(yml.contains("SHA256SUMS.txt"))
        assertTrue(yml.contains("github.event.inputs.dry_run != 'true' && github.ref == 'refs/heads/main'"))
        assertTrue(yml.contains("force_publish:"))
        assertTrue(yml.contains("tools/check_jp_dict_upstream_changes.py"))
        assertTrue(yml.contains("--compare-metadata"))
        assertTrue(yml.contains("steps.upstream_gate.outputs.has_changes == 'true'"))
        assertTrue(yml.contains("steps.content_gate.outputs.publish_jp == 'true'"))
        assertTrue(yml.contains("steps.content_gate.outputs.publish_jawiki == 'true'"))
        assertFalse("JP workflow must never touch main-head", yml.contains("main-head"))
        assertFalse(
            "JP workflow must never trigger or tag v* releases",
            Regex("""tags:\s*\[?\s*['"]?v\*""").containsMatchIn(yml) ||
                Regex("""git tag\b[^\n]*\bv[0-9*]""").containsMatchIn(yml)
        )
    }

    @Test
    fun `weekly-jp-lexicon-check workflow only triggers changed channels`() {
        val repoRoot = resolveRepoRoot()
        val yml = File(repoRoot, ".github/workflows/weekly-jp-lexicon-check.yml").readText(Charsets.UTF_8)

        assertTrue(yml.contains("tools/check_jp_dict_upstream_changes.py --json --fail-on-error"))
        assertTrue(yml.contains("build_dicts="))
        assertTrue(yml.contains("publish_jawiki="))
        assertTrue(yml.contains("-f dicts=\"\${BUILD_DICTS}\""))
        assertTrue(yml.contains("-f publish_jawiki=\"\${PUBLISH_JAWIKI}\""))
    }
}
