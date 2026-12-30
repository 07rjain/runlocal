package app.pocket.local

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class ReleaseFeedTest {
    private val repository = "owner/RunLocal"
    private fun release(tag: String = "v1.0.0", prerelease: Boolean = false, code: Int = 20) = JsonParser.parseString("""{
        "draft":false,"prerelease":$prerelease,"tag_name":"$tag",
        "html_url":"https://github.com/owner/RunLocal/releases/tag/$tag",
        "body":"Changes\n<!-- runlocal-version-code: $code -->",
        "assets":[{"name":"runlocal-${tag.removePrefix("v")}-arm64.apk","size":123,
          "browser_download_url":"https://github.com/owner/RunLocal/releases/download/$tag/runlocal-${tag.removePrefix("v")}-arm64.apk"}]
    }""").asJsonObject

    @Test fun stableChannelSeesOnlyNewerFullReleases() {
        val json = release()
        assertEquals(AppUpdate(20, "1.0.0", "https://github.com/owner/RunLocal/releases/tag/v1.0.0"),
            ReleaseFeed.parse(json.toString(), repository, 9))
        assertNull(ReleaseFeed.parse(json.toString(), repository, 20))
        assertNull(ReleaseFeed.parse(json.toString(), repository, 21))
    }

    @Test fun stableChannelRejectsPrereleasesDraftsAndNightlyTags() {
        assertNull(ReleaseFeed.parse(release(prerelease = true).toString(), repository, 9))
        assertNull(ReleaseFeed.parse(release(tag = "v1.0.0-rc8", prerelease = true).toString(), repository, 9))
        assertNull(ReleaseFeed.parse(release(tag = "nightly-2026.12.19", prerelease = true).toString(), repository, 9))
        val draft = release(); draft.addProperty("draft", true)
        assertNull(ReleaseFeed.parse(draft.toString(), repository, 9))
    }

    @Test fun nightlyChannelAcceptsOnlyDatedNightlyPrereleases() {
        val json = release(tag = "nightly-2026.12.19", prerelease = true, code = 26121901)
        json.getAsJsonArray("assets")[0].asJsonObject.addProperty("digest", "sha256:${"c".repeat(64)}")
        val update = ReleaseFeed.parse(json.toString(), repository, 26121900, ReleaseFeed.NIGHTLY)
        assertNotNull(update)
        assertEquals(26121901, update!!.versionCode)
        assertEquals("2026.12.19", update.versionName)
        assertTrue(update.nightly)
        assertEquals("runlocal-nightly-2026.12.19-arm64.apk", update.apk?.url?.substringAfterLast('/'))
        assertNull(ReleaseFeed.parse(json.toString(), repository, 26121901, ReleaseFeed.NIGHTLY))
        // A non-prerelease or a stable tag namespace never satisfies the nightly channel.
        assertNull(ReleaseFeed.parse(release(tag = "nightly-2026.12.19").toString(), repository, 0, ReleaseFeed.NIGHTLY))
        assertNull(ReleaseFeed.parse(release(prerelease = true).toString(), repository, 0, ReleaseFeed.NIGHTLY))
        // Sequence suffixes allow several nightlies on one day.
        assertNotNull(ReleaseFeed.parse(release(tag = "nightly-2026.12.19.2", prerelease = true, code = 26121902).toString(), repository, 0, ReleaseFeed.NIGHTLY))
    }

    @Test fun rejectsMissingAmbiguousOrOverflowingVersionMarker() {
        for (body in listOf("No marker", "<!-- runlocal-version-code: 999999999999999999999 -->", "<!-- runlocal-version-code: 20 --> <!-- runlocal-version-code: 21 -->")) {
            val json = release(); json.addProperty("body", body)
            assertNull(ReleaseFeed.parse(json.toString(), repository, 9))
        }
    }

    @Test fun requiresSameRepositoryReleaseAndArm64Asset() {
        val json = release(); json.addProperty("html_url", "https://evil.test/release")
        assertNull(ReleaseFeed.parse(json.toString(), repository, 9))
        val asset = release(); asset.getAsJsonArray("assets")[0].asJsonObject.addProperty("browser_download_url", "https://evil.test/app.apk")
        assertNull(ReleaseFeed.parse(asset.toString(), repository, 9))
        val missing = release(); missing.getAsJsonArray("assets").remove(0)
        assertNull(ReleaseFeed.parse(missing.toString(), repository, 9))
        assertNull(ReleaseFeed.parse(release().toString(), "other/repo", 9))
    }

    @Test fun rejectsUnsafeRepositoryAndTags() {
        for (repo in listOf("", "https://github.com/owner/repo", "../repo", "owner/repo/extra", "owner/repo?x=1")) assertFalse(ReleaseFeed.validRepository(repo))
        val json = release(); json.addProperty("tag_name", "../../escape")
        assertNull(ReleaseFeed.parse(json.toString(), repository, 9))
    }

    @Test fun exposesOnlyTheVerifiedApkFromTheRelease() {
        val json = release()
        val digest = "a".repeat(64)
        val apk = json.getAsJsonArray("assets")[0].asJsonObject
        apk.addProperty("digest", "sha256:$digest")
        assertEquals(UpdateApk(apk.get("browser_download_url").asString, 123, digest),
            ReleaseFeed.parse(json.toString(), repository, 9)?.apk)
        json.addProperty("body", json.get("body").asString + "\nAPK SHA-256: `${"b".repeat(64)}`")
        assertNull(ReleaseFeed.parse(json.toString(), repository, 9))
        apk.remove("digest")
        assertEquals("b".repeat(64), ReleaseFeed.parse(json.toString(), repository, 9)?.apk?.sha256)
        apk.addProperty("size", ReleaseFeed.MAX_APK_BYTES + 1)
        assertNull(ReleaseFeed.parse(json.toString(), repository, 9))
    }

    @Test fun nightlyFeedKeepsOnlyTheHighestValidNightlyEntry() {
        val older = release(tag = "nightly-2026.12.18", prerelease = true, code = 26121801)
        val newer = release(tag = "nightly-2026.12.19", prerelease = true, code = 26121901)
        val stable = release()
        val feed = "[" + listOf(stable, older, newer).joinToString(",") { it.toString() } + "]"
        val update = ReleaseFeed.parseFeed(feed, repository, 26121801, ReleaseFeed.NIGHTLY)
        assertNotNull(update)
        assertEquals(26121901, update!!.versionCode)
        assertTrue(update.nightly)
    }
}
