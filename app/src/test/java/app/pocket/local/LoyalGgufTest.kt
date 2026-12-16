package app.pocket.local

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class LoyalGgufTest {
    @Test fun thinkTagParserSplitsPrefilledThinkingAcrossArbitraryChunkBoundaries() {
        val parser = ThinkTagParser(startsInThink = true)
        val chunks = listOf("Let me ", "check 2+2.", "</thi", "nk>\n\n", "The answer ", "is 4.")
        var last = TextReply("")
        for (chunk in chunks) {
            last = parser.append(chunk)
            assertFalse("Partial tag leaked into text: ${last.text}", last.text.contains("</thi"))
            assertFalse("Partial tag leaked into reasoning: ${last.reasoning}", last.reasoning.contains("</thi"))
        }
        val final = parser.finish()
        assertEquals("Let me check 2+2.", final.reasoning)
        assertEquals("The answer is 4.", final.text)
    }

    @Test fun thinkTagParserHandlesExplicitOpenAndCloseTagsAndTrailingAngleBracket() {
        val parser = ThinkTagParser(startsInThink = false)
        parser.append("<thi")
        parser.append("nk>step 1</th")
        parser.append("ink>\n\nx <")
        val final = parser.finish()
        assertEquals("step 1", final.reasoning)
        assertEquals("x <", final.text)
    }

    @Test fun loyalGgufReportsCpuOnlyProcessorAndStreamingRamBudget() {
        val support = processorSupportFor("text:loyal", isGguf = true, textAdapter = LoyalGguf.adapter)
        assertFalse(support.supportsGpu)
        assertTrue(support.cpuOnlyReason.contains("TQ1_0"))
    }

    @Test fun catalogLoyal6GbEntryUsesPinnedAdapterAndFitsEightGigabytePhone() {
        val catalog = ModelCatalog.parse(File("src/main/assets", CatalogRepository.ASSET).readText(), strictAdapters = true)
        val loyal = catalog.single { it.id == "loyal-6gb" }
        assertEquals(ModelTask.CHAT, loyal.task)
        assertTrue(loyal.experimental)
        assertEquals(6_163_839_520L, loyal.downloadBytes)
        assertEquals(LoyalGguf.streamingRamBytes, loyal.memoryBytes)
        val plan = (loyal.source as CatalogSource.Download).plan
        assertEquals(LoyalGguf.adapter, plan.textAdapter)
        assertEquals("gguf", plan.family)
        assertEquals(LoyalGguf.adapter, ModelSetupPlan.fromJson(plan.toJson()).textAdapter)

        val gib = 1024L * MIB
        val phone8g = CatalogDevice(8 * gib, 3 * gib, false, 10 * gib)
        assertEquals(FitLevel.GOOD, phone8g.fit(loyal, loyal.downloadBytes, available = true, installed = false))
        val phoneLowStorage = phone8g.copy(freeStorage = 5 * gib)
        assertEquals(FitLevel.NEEDS_STORAGE, phoneLowStorage.fit(loyal, loyal.downloadBytes, available = true, installed = false))
        val phone2g = phone8g.copy(totalRam = 2 * gib, availableRam = 1 * gib)
        assertEquals(FitLevel.LOW_RAM, phone2g.fit(loyal, loyal.downloadBytes, available = true, installed = false))
    }

    @Test fun vaultRoundTripsLoyalTextAdapter() {
        val manifest = VaultTextManifest(
            id = "TEXT-sha256-" + "a".repeat(64),
            name = "Loyal 6GB (27B Ternary)",
            fileName = "loyal-6gb.gguf",
            size = 6_163_839_520L,
            sha256 = "fd6c4ab8bad7bd626b70c14fe139818b2501c54ced96130672afc01aed8ec079",
            textAdapter = LoyalGguf.adapter
        )
        assertEquals(manifest, VaultFormat.decodeText(VaultFormat.encodeText(manifest)))
    }
}
