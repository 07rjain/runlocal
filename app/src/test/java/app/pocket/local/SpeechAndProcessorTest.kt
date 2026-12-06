package app.pocket.local

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SpeechAndProcessorTest {

    @Test fun perModelProcessorSupportMatchesEachRuntimeCapability() {
        assertTrue(processorSupportFor("text:qwen3", isGguf = false).supportsGpu)
        assertTrue(processorSupportFor("text:qwen25-gguf", isGguf = true).supportsGpu)
        assertTrue(processorSupportFor("text:qwen25-gguf", isGguf = true).gpuEngine.contains("OpenCL"))
        assertTrue(processorSupportFor("image:sd15").supportsGpu)
        assertTrue(processorSupportFor("image:sdxl").supportsGpu)
        assertTrue(processorSupportFor("image:moss").supportsGpu)
        assertTrue(processorSupportFor("speech:kitten-2-pico-en-int4:eleanor", speechBackend = SpeechModelCatalog.KITTEN_PICO_BACKEND).supportsGpu)
        assertTrue(processorSupportFor("speech:bluev3-noa:noa", speechBackend = RecipeAdapter.BLUE.backend).supportsGpu)
        assertTrue(processorSupportFor("speech:kokoro:0", speechBackend = RecipeAdapter.KOKORO.backend).supportsGpu)
        assertTrue(processorSupportFor("speech:piper:0", speechBackend = RecipeAdapter.PIPER.backend).supportsGpu)
        assertTrue(processorSupportFor("transcription:whisper").supportsGpu)
        assertTrue(processorSupportFor("world:tinyrealm-45m").supportsGpu)
        assertTrue(processorSupportFor("world:tinyrealm-45m").gpuEngine.contains("NNAPI"))
        assertFalse(processorSupportFor("speech:underdog-woof-v1:juno", speechBackend = SpeechModelCatalog.WOOF_BACKEND).supportsGpu)
        assertFalse(processorSupportFor(RecognitionMode.MIRAGE_KEY).supportsGpu)
        assertFalse(processorSupportFor("ocr:tesseract-eng").supportsGpu)
        assertFalse(processorSupportFor("ocr:tesseract-eng", speechBackend = RecipeAdapter.TESSERACT.backend).supportsGpu)
        val liteRtOcr = processorSupportFor("ocr:paddleocr-vl-1.6", speechBackend = RecipeAdapter.LITERT_OCR.backend)
        assertTrue(liteRtOcr.supportsGpu)
        assertTrue(liteRtOcr.gpuEngine.contains("LiteRT-LM"))
    }

    @Test fun voiceModelsShareOneProcessorKeyAcrossVoices() {
        assertEquals("speech:kitten-2-pico-en-int4", processingPreferenceKey("speech:kitten-2-pico-en-int4:eleanor"))
        assertEquals("speech:kitten-2-pico-en-int4", processingPreferenceKey("speech:kitten-2-pico-en-int4:frank"))
        assertEquals("text:model-1", processingPreferenceKey("text:model-1"))
        assertEquals("image:sd15", processingPreferenceKey("image:sd15"))
    }

    @Test fun sherpaProviderSwitchesBetweenCpuAndNnapi() {
        assertEquals("cpu", sherpaProvider(ProcessingBackend.CPU))
        assertEquals("nnapi", sherpaProvider(ProcessingBackend.GPU))
        assertTrue(optimalCpuThreads() in 2..6)
    }

    @Test fun woofFrontendNormalizesSplitsEncodesAndRespells() {
        assertEquals("twenty five dollars and fifty cents", WoofFrontend.normalize("$25.50"))
        assertEquals("nine thirty AM", WoofFrontend.normalize("9:30 am"))
        assertEquals("Doctor Smith arrived on October twenty first, twenty twenty six.", WoofFrontend.normalize("Dr. Smith arrived on 2026-10-21."))
        assertEquals("seventy five percent", WoofFrontend.normalize("75%"))
        assertEquals(listOf(1, 37, 8, 15, 15, 18), WoofFrontend.encodeText("Hello").take(6))

        val longSentence = "This is a moderately long sentence with several clauses, and it should split cleanly at punctuation or a conjunction so every piece stays bounded."
        val pieces = WoofFrontend.splitText(longSentence, clauseMax = 75)
        assertTrue(pieces.size >= 2)
        assertTrue(pieces.all { it.isNotBlank() })

        val respellAsset = File("src/main/assets/woof/respell.tsv")
        assertTrue("Bundled respell.tsv must exist", respellAsset.isFile)
        val respeller = WoofFrontend.Respeller(respellAsset.inputStream())
        val respelled = WoofFrontend.normalize("Siobhan cooked gnocchi.", respeller)
        assertNotEquals("Siobhan cooked gnocchi.", respelled)
    }

    @Test fun blueTextFrontendCleansTagsChunksAndNormalizesIpa() {
        val parts = BlueTextFrontend.parts("Hello [laughs] world. Second sentence!", pronounce = { it })
        assertEquals(listOf("Hello world.", "Second sentence!"), parts)
        assertEquals("ʧɑːʤ.", BlueTextFrontend.normalizeIpa("tʃɑːdʒ"))
        assertEquals("ʦaɪt.", BlueTextFrontend.normalizeIpa("t͡saɪt"))
    }

    @Test fun worldActionClampsOutOfRangeAndNonFiniteInputs() {
        val clamped = WorldAction(
            steer = 2.5f,
            pitch = Float.NaN,
            throttle = -0.3f,
            boost = Float.POSITIVE_INFINITY,
            strafe = -4.0f
        ).clamped()
        assertEquals(1f, clamped.steer, 0f)
        assertEquals(-1f, clamped.pitch, 0f)
        assertEquals(0f, clamped.throttle, 0f)
        assertEquals(0f, clamped.boost, 0f)
        assertEquals(-1f, clamped.strafe, 0f)
        assertEquals(4, WorldModelCatalog.presets.size)
        assertEquals(listOf("seed_0.f16", "seed_1.f16", "seed_2.f16", "seed_3.f16"), WorldModelCatalog.presets.map { it.fileName })
    }

    @Test fun liteRtOcrModesAndEngineConfigSeparateCpuAndGpuCaches() {
        assertEquals("OCR:", LiteRtOcrMode.TEXT.prompt)
        assertEquals("Table Recognition:", LiteRtOcrMode.TABLE.prompt)
        assertEquals("Formula Recognition:", LiteRtOcrMode.FORMULA.prompt)
        assertEquals("Chart Recognition:", LiteRtOcrMode.CHART.prompt)
        assertEquals("Seal Recognition:", LiteRtOcrMode.SEAL.prompt)
        assertEquals(LiteRtOcrMode.TABLE, LiteRtOcrMode.fromName("TABLE"))
        assertEquals(LiteRtOcrMode.TEXT, LiteRtOcrMode.fromName("unknown"))
        assertEquals(LiteRtOcrMode.TEXT, LiteRtOcrMode.fromName(null))

        val cacheRoot = java.nio.file.Files.createTempDirectory("litert-ocr-test").toFile()
        try {
            val model = File(cacheRoot, "model.litertlm")
            val cpu = liteRtOcrEngineConfig("paddleocr-vl-1.6", model, ProcessingBackend.CPU, cacheRoot)
            val gpu = liteRtOcrEngineConfig("paddleocr-vl-1.6", model, ProcessingBackend.GPU, cacheRoot)
            assertEquals(model.absolutePath, cpu.modelPath)
            assertEquals(LITE_RT_OCR_CONTEXT_TOKENS, cpu.maxNumTokens)
            assertEquals(1, cpu.maxNumImages)
            assertNotNull(cpu.visionBackend)
            assertNotNull(gpu.visionBackend)
            assertTrue(cpu.cacheDir.orEmpty().contains("litert-${TextRuntimeInfo.VERSION}/ocr/paddleocr-vl-1.6/cpu"))
            assertTrue(gpu.cacheDir.orEmpty().contains("litert-${TextRuntimeInfo.VERSION}/ocr/paddleocr-vl-1.6/gpu"))
            assertNotEquals(cpu.cacheDir, gpu.cacheDir)
        } finally {
            cacheRoot.deleteRecursively()
        }
    }
}
