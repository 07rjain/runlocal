package app.pocket.local

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelVaultTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun textManifestRoundTripsAndRejectsUnsafePaths() {
        val original = VaultTextManifest(
            id = "qwen3-0.6b",
            name = "Qwen3 0.6B Thinking",
            fileName = "qwen3-0.6b.litertlm",
            size = 347_251_840L,
            sha256 = "a".repeat(64),
            textAdapter = QwenThinking.adapter
        )
        val decoded = VaultFormat.decodeText(VaultFormat.encodeText(original))
        assertEquals(original, decoded)

        val bad = VaultFormat.encodeText(original.copy(fileName = "../evil.litertlm"))
        assertThrows(IllegalArgumentException::class.java) { VaultFormat.decodeText(bad) }
    }

    @Test fun imageManifestRoundTripsWithProfileAndRole() {
        val original = VaultImageManifest(
            id = "sd15-q4",
            name = "Stable Diffusion 1.5",
            role = ModelRole.CHECKPOINT,
            profile = "sd15",
            fileName = "sd15-q4.gguf",
            remoteKey = "sd15-q4",
            size = 1_566_768_416L,
            sha256 = "b".repeat(64)
        )
        assertEquals(original, VaultFormat.decodeImage(VaultFormat.encodeImage(original)))
    }

    @Test fun recipeManifestRoundTripsTinyRealmAndBuiltins() {
        val asset = File("src/main/assets", CatalogRepository.ASSET)
        val tinyrealm = (ModelCatalog.parse(asset.readText(), strictAdapters = true)
            .single { it.id == "tinyrealm-45m" }.source as CatalogSource.Speech).spec
        assertEquals(tinyrealm, VaultFormat.decodeRecipe(VaultFormat.encodeRecipe(tinyrealm)))

        val builtin = SpeechModelCatalog.find("kitten-2-pico-en-int4")
        assertEquals(builtin, VaultFormat.decodeRecipe(VaultFormat.encodeRecipe(builtin)))
    }

    @Test fun digestFileComputesExactSha256AndGitSha1() {
        val f = File(temp.root, "sample.bin")
        f.writeText("hello runlocal")
        assertEquals("953e3f27155277809df8eb99a5facfe395d0ff40e7f575a4632bc96fb3cd0e39", VaultFormat.digestFile(f, "sha256"))
        assertEquals("8460d10cbdd985ec27eb85538121fb89aea23ea4", VaultFormat.digestFile(f, "git-sha1"))
    }

    @Test fun autoBackupTogglePersistsDirectlyOnDisk() {
        val dir = temp.newFolder("files")
        assertTrue(VaultFormat.isAutoBackupEnabled(dir))
        VaultFormat.setAutoBackupEnabled(dir, false)
        assertFalse(VaultFormat.isAutoBackupEnabled(dir))
        VaultFormat.setAutoBackupEnabled(dir, true)
        assertTrue(VaultFormat.isAutoBackupEnabled(dir))
    }
}
