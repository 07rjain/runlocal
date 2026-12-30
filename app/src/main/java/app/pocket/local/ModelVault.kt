package app.pocket.local

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.AtomicFile
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

internal data class VaultTextManifest(
    val id: String,
    val name: String,
    val fileName: String,
    val size: Long,
    val sha256: String,
    val textAdapter: String?
)

internal data class VaultImageManifest(
    val id: String,
    val name: String,
    val role: ModelRole,
    val profile: String,
    val fileName: String,
    val remoteKey: String,
    val size: Long,
    val sha256: String
)

internal data class VaultRestoreSummary(
    val restored: Int,
    val skipped: Int,
    val failed: Int,
    val names: List<String>
)

internal data class VaultBackupSummary(
    val backedUp: Int,
    val skipped: Int,
    val failed: Int
)

/**
 * Pure manifest & verification helpers kept Android-free for unit tests.
 */
internal object VaultFormat {
    const val ROOT_FOLDER = "RunLocalModels"
    const val TEXT_SUBDIR = "text"
    const val IMAGE_SUBDIR = "image"
    const val RECIPES_SUBDIR = "recipes"
    const val MANIFEST_SUFFIX = ".runlocal.json"
    const val RECIPE_MANIFEST = "recipe.runlocal.json"
    const val AUTO_BACKUP_DISABLED_FILE = "model-vault-disabled"
    const val BACKUP_HEADROOM_BYTES = 512L * MIB

    fun isAutoBackupEnabled(filesDir: File): Boolean = !File(filesDir, AUTO_BACKUP_DISABLED_FILE).exists()

    fun setAutoBackupEnabled(filesDir: File, enabled: Boolean) {
        val marker = File(filesDir, AUTO_BACKUP_DISABLED_FILE)
        if (enabled) {
            marker.delete()
        } else {
            filesDir.mkdirs()
            val tmp = File(filesDir, "$AUTO_BACKUP_DISABLED_FILE.tmp")
            tmp.writeText("0")
            if (!tmp.renameTo(marker)) {
                marker.writeText("0")
                tmp.delete()
            }
        }
    }

    private val safeId = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    private val sha256Pattern = Regex("[0-9a-f]{64}")

    fun isSafeSegment(segment: String): Boolean =
        segment.isNotBlank() && segment != "." && segment != ".." &&
            !segment.contains('/') && !segment.contains('\\') &&
            segment.none(Char::isISOControl) && segment.length <= 160

    fun encodeText(m: VaultTextManifest): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("kind", "text")
        addProperty("id", m.id)
        addProperty("name", m.name)
        addProperty("fileName", m.fileName)
        addProperty("size", m.size)
        addProperty("sha256", m.sha256)
        if (m.textAdapter != null) addProperty("textAdapter", m.textAdapter)
    }.toString()

    fun decodeText(json: String): VaultTextManifest {
        val obj = JsonParser.parseString(json).asJsonObject
        require(obj.get("version")?.asInt == 1 && obj.get("kind")?.asString == "text") { "Invalid text backup manifest." }
        val id = obj.get("id")?.asString.orEmpty()
        val name = obj.get("name")?.asString.orEmpty().trim()
        val fileName = obj.get("fileName")?.asString.orEmpty()
        val size = obj.get("size")?.asLong ?: -1L
        val sha = obj.get("sha256")?.takeIf { !it.isJsonNull }?.asString.orEmpty().lowercase()
        val adapter = obj.get("textAdapter")?.takeIf { !it.isJsonNull }?.asString?.ifBlank { null }
        require(safeId.matches(id)) { "Invalid backup model id." }
        require(name.isNotBlank() && name.length <= 160) { "Invalid backup model name." }
        require(isSafeSegment(fileName) && fileName.substringAfterLast('.', "").lowercase() in listOf("litertlm", "gguf")) {
            "Invalid backup model filename."
        }
        require(size > 0L) { "Invalid backup model size." }
        require(sha.isEmpty() || sha256Pattern.matches(sha)) { "Invalid backup sha256." }
        require(adapter == null || adapter == QwenThinking.adapter || adapter == LoyalGguf.adapter) { "Unsupported backup text adapter." }
        return VaultTextManifest(id, name, fileName, size, sha, adapter)
    }

    fun encodeImage(m: VaultImageManifest): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("kind", "image")
        addProperty("id", m.id)
        addProperty("name", m.name)
        addProperty("role", m.role.name)
        addProperty("profile", m.profile)
        addProperty("fileName", m.fileName)
        addProperty("remoteKey", m.remoteKey)
        addProperty("size", m.size)
        addProperty("sha256", m.sha256)
    }.toString()

    fun decodeImage(json: String): VaultImageManifest {
        val obj = JsonParser.parseString(json).asJsonObject
        require(obj.get("version")?.asInt == 1 && obj.get("kind")?.asString == "image") { "Invalid image backup manifest." }
        val id = obj.get("id")?.asString.orEmpty()
        val name = obj.get("name")?.asString.orEmpty().trim()
        val role = ModelRole.valueOf(obj.get("role")?.asString.orEmpty())
        val profile = obj.get("profile")?.takeIf { !it.isJsonNull }?.asString?.takeIf { it in IMAGE_PROFILES } ?: "sd15"
        val fileName = obj.get("fileName")?.asString.orEmpty()
        val remoteKey = obj.get("remoteKey")?.takeIf { !it.isJsonNull }?.asString ?: id
        val size = obj.get("size")?.asLong ?: -1L
        val sha = obj.get("sha256")?.takeIf { !it.isJsonNull }?.asString.orEmpty().lowercase()
        require(safeId.matches(id)) { "Invalid backup image id." }
        require(name.isNotBlank() && name.length <= 160) { "Invalid backup image name." }
        require(isSafeSegment(fileName) && fileName.substringAfterLast('.', "").lowercase() in listOf("gguf", "safetensors", "json")) {
            "Invalid backup image filename."
        }
        require(size > 0L) { "Invalid backup image size." }
        require(sha.isEmpty() || sha256Pattern.matches(sha)) { "Invalid backup image sha256." }
        return VaultImageManifest(id, name, role, profile, fileName, remoteKey, size, sha)
    }

    fun encodeRecipe(spec: SpeechModelSpec): String = JsonObject().apply {
        addProperty("version", 1)
        addProperty("kind", "recipe")
        addProperty("id", spec.id)
        if (spec.catalogId != null) addProperty("spec", RecipeAdapter.encode(spec))
        else addProperty("builtin", true)
    }.toString()

    fun decodeRecipe(json: String): SpeechModelSpec {
        val obj = JsonParser.parseString(json).asJsonObject
        require(obj.get("version")?.asInt == 1 && obj.get("kind")?.asString == "recipe") { "Invalid recipe backup manifest." }
        return if (obj.get("builtin")?.takeIf { !it.isJsonNull }?.asBoolean == true) {
            SpeechModelCatalog.find(obj.get("id")?.asString.orEmpty())
        } else {
            RecipeAdapter.decode(obj.get("spec")?.asString.orEmpty())
        }
    }

    fun digestFile(file: File, hashType: String = "sha256"): String {
        val algorithm = if (hashType == "git-sha1") "SHA-1" else "SHA-256"
        val md = MessageDigest.getInstance(algorithm)
        if (hashType == "git-sha1") {
            md.update("blob ${file.length()}\u0000".toByteArray(Charsets.US_ASCII))
        }
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}

/**
 * Keeps verified model copies in `Downloads/RunLocalModels/` using Scoped Storage (`MediaStore.Downloads`,
 * zero runtime permissions) so models survive uninstall/reinstall and can be restored in one tap via SAF.
 */
internal class ModelVault(private val context: Context) {
    private val appContext = context.applicationContext

    // Direct file marker avoids Android's cross-process SharedPreferences cache between main and :downloads.
    var autoBackupEnabled: Boolean
        get() = VaultFormat.isAutoBackupEnabled(appContext.filesDir)
        set(value) { VaultFormat.setAutoBackupEnabled(appContext.filesDir, value) }

    fun initialPickerUri(): Uri = DocumentsContract.buildDocumentUri(
        "com.android.externalstorage.documents",
        "primary:${Environment.DIRECTORY_DOWNLOADS}/${VaultFormat.ROOT_FOLDER}"
    )

    fun backupTextModelIfEnabled(model: LocalModel, sha256: String = "") {
        if (!autoBackupEnabled) return
        runCatching { backupTextModel(model, sha256) }
    }

    fun backupImageAssetIfEnabled(asset: ImageAsset, profile: String, sha256: String = "") {
        if (!autoBackupEnabled) return
        runCatching { backupImageAsset(asset, profile, sha256) }
    }

    fun backupRecipeIfEnabled(spec: SpeechModelSpec) {
        if (!autoBackupEnabled) return
        runCatching { backupRecipe(spec) }
    }

    fun backupAllInstalled(progress: (String) -> Unit = {}): VaultBackupSummary {
        var backedUp = 0
        var skipped = 0
        var failed = 0

        val textModels = ModelStore(appContext).models()
        for (model in textModels) {
            progress("Backing up ${model.name}…")
            when (runCatching { backupTextModel(model, "") }.getOrNull()) {
                true -> backedUp++
                false -> skipped++
                null -> failed++
            }
        }

        val imageStore = ImageStore(appContext)
        for (profile in imageStore.configuredProfiles()) {
            val files = (imageStore.roles(profile) + ModelRole.LORA).mapNotNull { imageStore.assigned(it, profile) }.distinctBy { it.id }
            for (asset in files) {
                progress("Backing up ${asset.name}…")
                when (runCatching { backupImageAsset(asset, profile, "") }.getOrNull()) {
                    true -> backedUp++
                    false -> skipped++
                    null -> failed++
                }
            }
        }

        val speechStore = SpeechModelStore(appContext)
        for (spec in speechStore.recipes().filter { speechStore.installed(it) }) {
            progress("Backing up ${spec.title}…")
            when (runCatching { backupRecipe(spec) }.getOrNull()) {
                true -> backedUp++
                false -> skipped++
                null -> failed++
            }
        }

        return VaultBackupSummary(backedUp, skipped, failed)
    }

    /** Returns true if newly copied, false if skipped (already backed up or low storage). */
    fun backupTextModel(model: LocalModel, sha256: String): Boolean {
        if (!model.file.isFile) return false
        val size = model.file.length()
        if (!hasHeadroom(size)) return false
        val relDir = "${Environment.DIRECTORY_DOWNLOADS}/${VaultFormat.ROOT_FOLDER}/${VaultFormat.TEXT_SUBDIR}/"
        val fileName = "${model.id}.${model.file.extension}"
        val copied = writeFileToDownloads(relDir, fileName, model.file, size)
        val manifest = VaultFormat.encodeText(VaultTextManifest(model.id, model.name, fileName, size, sha256, model.textAdapter))
        writeBytesToDownloads(relDir, "${model.id}${VaultFormat.MANIFEST_SUFFIX}", manifest.encodeToByteArray(), "application/json")
        return copied
    }

    fun backupImageAsset(asset: ImageAsset, profile: String, sha256: String): Boolean {
        if (!asset.file.isFile) return false
        val size = asset.file.length()
        if (!hasHeadroom(size)) return false
        val relDir = "${Environment.DIRECTORY_DOWNLOADS}/${VaultFormat.ROOT_FOLDER}/${VaultFormat.IMAGE_SUBDIR}/"
        val fileName = "${asset.id}.${asset.file.extension}"
        val copied = writeFileToDownloads(relDir, fileName, asset.file, size)
        val manifest = VaultFormat.encodeImage(
            VaultImageManifest(asset.id, asset.name, asset.role, profile, fileName, asset.remoteKey, size, sha256)
        )
        writeBytesToDownloads(relDir, "${asset.id}${VaultFormat.MANIFEST_SUFFIX}", manifest.encodeToByteArray(), "application/json")
        return copied
    }

    fun backupRecipe(spec: SpeechModelSpec): Boolean {
        val store = SpeechModelStore(appContext)
        if (!store.installed(spec)) return false
        if (!hasHeadroom(spec.downloadBytes)) return false
        val baseRel = "${Environment.DIRECTORY_DOWNLOADS}/${VaultFormat.ROOT_FOLDER}/${VaultFormat.RECIPES_SUBDIR}/${spec.id}/"
        var anyCopied = false
        for (remote in spec.files) {
            val localFile = store.file(spec, remote)
            if (!localFile.isFile) return false
            val localRel = remote.localPath ?: remote.path
            val parent = localRel.substringBeforeLast('/', "")
            val leaf = localRel.substringAfterLast('/')
            val relDir = if (parent.isEmpty()) baseRel else "$baseRel$parent/"
            if (writeFileToDownloads(relDir, leaf, localFile, remote.size)) anyCopied = true
        }
        val manifest = VaultFormat.encodeRecipe(spec)
        writeBytesToDownloads(baseRel, VaultFormat.RECIPE_MANIFEST, manifest.encodeToByteArray(), "application/json")
        return anyCopied
    }

    /** Restores verified models from a user-chosen SAF folder (e.g. `Downloads/RunLocalModels`). */
    fun restoreFromTree(treeUri: Uri, progress: (String) -> Unit = {}): VaultRestoreSummary {
        val resolver = appContext.contentResolver
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootChildren = listChildren(treeUri, rootDocId)
        // Accept either `Downloads/RunLocalModels` directly or a parent folder containing `RunLocalModels`.
        val vaultDocId = rootChildren.firstOrNull { it.isDir && it.name.equals(VaultFormat.ROOT_FOLDER, ignoreCase = true) }?.docId
            ?: rootDocId
        val sections = listChildren(treeUri, vaultDocId).associateBy { it.name.lowercase() }

        var restored = 0
        var skipped = 0
        var failed = 0
        val names = mutableListOf<String>()

        // 1. Restore text models
        sections[VaultFormat.TEXT_SUBDIR]?.takeIf { it.isDir }?.let { dir ->
            val files = listChildren(treeUri, dir.docId)
            val byName = files.filterNot { it.isDir }.associateBy { it.name }
            for (item in files.filter { !it.isDir && it.name.endsWith(VaultFormat.MANIFEST_SUFFIX) }) {
                val res = runCatching {
                    val text = readSmallText(treeUri, item.docId)
                    val manifest = VaultFormat.decodeText(text)
                    val dataDoc = byName[manifest.fileName] ?: error("Missing ${manifest.fileName}")
                    progress("Restoring ${manifest.name}…")
                    restoreTextModel(treeUri, dataDoc, manifest)
                }
                res.onSuccess { added ->
                    if (added != null) { restored++; names.add(added) } else skipped++
                }.onFailure { failed++ }
            }
        }

        // 2. Restore image models
        sections[VaultFormat.IMAGE_SUBDIR]?.takeIf { it.isDir }?.let { dir ->
            val files = listChildren(treeUri, dir.docId)
            val byName = files.filterNot { it.isDir }.associateBy { it.name }
            for (item in files.filter { !it.isDir && it.name.endsWith(VaultFormat.MANIFEST_SUFFIX) }) {
                val res = runCatching {
                    val text = readSmallText(treeUri, item.docId)
                    val manifest = VaultFormat.decodeImage(text)
                    val dataDoc = byName[manifest.fileName] ?: error("Missing ${manifest.fileName}")
                    progress("Restoring ${manifest.name}…")
                    restoreImageAsset(treeUri, dataDoc, manifest)
                }
                res.onSuccess { added ->
                    if (added != null) { restored++; names.add(added) } else skipped++
                }.onFailure { failed++ }
            }
        }

        // 3. Restore multi-file recipes (TinyRealm-45M, Whisper, Zipformer, Kokoro, BlueV3, Kitten, Woof, Tesseract)
        sections[VaultFormat.RECIPES_SUBDIR]?.takeIf { it.isDir }?.let { dir ->
            for (entryDir in listChildren(treeUri, dir.docId).filter { it.isDir }) {
                val children = listChildren(treeUri, entryDir.docId)
                val manifestDoc = children.firstOrNull { !it.isDir && it.name == VaultFormat.RECIPE_MANIFEST } ?: continue
                val res = runCatching {
                    val spec = VaultFormat.decodeRecipe(readSmallText(treeUri, manifestDoc.docId))
                    progress("Restoring ${spec.title}…")
                    restoreRecipe(treeUri, entryDir.docId, spec)
                }
                res.onSuccess { added ->
                    if (added != null) { restored++; names.add(added) } else skipped++
                }.onFailure { failed++ }
            }
        }

        // Suppress unused-variable warning if resolver isn't referenced directly above
        resolver.persistedUriPermissions
        return VaultRestoreSummary(restored, skipped, failed, names)
    }

    private fun restoreTextModel(treeUri: Uri, dataDoc: SafEntry, m: VaultTextManifest): String? {
        val store = ModelStore(appContext)
        if (store.models().any { it.id == m.id && it.size == m.size }) return null
        val modelsDir = File(appContext.filesDir, "models").apply { mkdirs() }
        require(StatFs(modelsDir.path).availableBytes > m.size + MODEL_STORAGE_RESERVE) { "Not enough free storage." }
        val ext = m.fileName.substringAfterLast('.').lowercase()
        val part = File(modelsDir, "${m.id}.vault.part")
        val dest = File(modelsDir, "${m.id}.$ext")
        try {
            copyDocToFile(treeUri, dataDoc.docId, part, m.size)
            if (m.sha256.isNotEmpty()) {
                require(VaultFormat.digestFile(part, "sha256") == m.sha256) { "Checksum mismatch for ${m.name}." }
            }
            ModelInspector.validate(part, m.fileName, ModelRole.TEXT)
            check(part.renameTo(dest)) { "Could not save restored model." }
            val meta = JSONObject().put("name", m.name).put("textAdapter", m.textAdapter)
            atomicWriteBytes(File(modelsDir, "${m.id}.meta"), meta.toString().toByteArray())
            return m.name
        } finally {
            part.delete()
        }
    }

    private fun restoreImageAsset(treeUri: Uri, dataDoc: SafEntry, m: VaultImageManifest): String? {
        val imageStore = ImageStore(appContext)
        if (imageStore.assets().any { it.id == m.id && it.file.length() == m.size }) return null
        val dir = File(appContext.filesDir, "image-models").apply { mkdirs() }
        require(StatFs(dir.path).availableBytes > m.size + MODEL_STORAGE_RESERVE) { "Not enough free storage." }
        val ext = m.fileName.substringAfterLast('.').lowercase()
        val part = File(dir, "${m.id}.vault.part")
        val dest = File(dir, "${m.id}.$ext")
        try {
            copyDocToFile(treeUri, dataDoc.docId, part, m.size)
            if (m.sha256.isNotEmpty()) {
                require(VaultFormat.digestFile(part, "sha256") == m.sha256) { "Checksum mismatch for ${m.name}." }
            }
            ModelInspector.validate(part, m.fileName, m.role)
            check(part.renameTo(dest)) { "Could not save restored image model." }
            val meta = JSONObject().put("name", m.name).put("role", m.role.name).put("extension", ext).put("remoteKey", m.remoteKey)
            atomicWriteBytes(File(dir, "${m.id}.meta"), meta.toString().toByteArray())
            val asset = ImageAsset(m.id, m.name, m.role, dest, m.remoteKey)
            if (imageStore.assigned(m.role, m.profile) == null) {
                imageStore.assign(m.role, asset, m.profile)
            }
            return m.name
        } finally {
            part.delete()
        }
    }

    private fun restoreRecipe(treeUri: Uri, recipeDirDocId: String, spec: SpeechModelSpec): String? {
        val store = SpeechModelStore(appContext)
        if (store.installed(spec)) return null
        val root = store.modelDirectory(spec).apply { check(mkdirs() || isDirectory) { "Could not create recipe folder." } }
        require(StatFs(root.path).availableBytes > spec.downloadBytes + SPEECH_STORAGE_RESERVE) { "Not enough free storage." }

        // Save recipe descriptor if it's a catalog recipe (e.g. TinyRealm-45M, Whisper, Kokoro, BlueV3, Tesseract).
        if (spec.catalogId != null) {
            val baseDir = File(appContext.filesDir, "speech-models").apply { mkdirs() }
            atomicWriteBytes(File(baseDir, "${spec.id}.json"), RecipeAdapter.encode(spec).encodeToByteArray())
        }

        for (remote in spec.files) {
            val localRel = remote.localPath ?: remote.path
            val srcDocId = findRelativeDoc(treeUri, recipeDirDocId, localRel)
                ?: error("Missing ${localRel} in backup.")
            val destination = store.file(spec, remote)
            destination.parentFile?.mkdirs()
            val part = File(destination.path + ".vault.part")
            try {
                copyDocToFile(treeUri, srcDocId, part, remote.size)
                require(VaultFormat.digestFile(part, remote.hashType) == remote.digest) {
                    "Integrity check failed for ${localRel}."
                }
                check(part.renameTo(destination)) { "Could not save restored file ${localRel}." }
            } finally {
                part.delete()
            }
        }

        val ready = File(root, "ready")
        val atomic = AtomicFile(ready)
        val out = atomic.startWrite()
        try {
            out.write(speechReadySignature(spec).toByteArray())
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
        return spec.title
    }

    private fun hasHeadroom(bytes: Long): Boolean {
        val root = Environment.getExternalStorageDirectory()
        return runCatching { StatFs(root.path).availableBytes > bytes + VaultFormat.BACKUP_HEADROOM_BYTES }
            .getOrDefault(false)
    }

    private fun writeFileToDownloads(relPath: String, displayName: String, source: File, expectedSize: Long): Boolean {
        val resolver = appContext.contentResolver
        val existing = findDownload(relPath, displayName)
        if (existing != null && existing.second == expectedSize) return false
        if (existing != null) runCatching { resolver.delete(existing.first, null, null) }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create backup entry for $displayName.")
        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                source.inputStream().use { input ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                    }
                    output.flush()
                }
            } ?: error("Could not write backup file $displayName.")
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return true
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun writeBytesToDownloads(relPath: String, displayName: String, bytes: ByteArray, mimeType: String) {
        val resolver = appContext.contentResolver
        findDownload(relPath, displayName)?.let { runCatching { resolver.delete(it.first, null, null) } }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        try {
            resolver.openOutputStream(uri, "w")?.use { it.write(bytes); it.flush() }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
        }
    }

    private fun findDownload(relPath: String, displayName: String): Pair<Uri, Long>? {
        val resolver = appContext.contentResolver
        val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        val args = arrayOf(relPath, displayName)
        resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, projection, selection, args, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                val size = cursor.getLong(1)
                return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id) to size
            }
        }
        return null
    }

    private data class SafEntry(val docId: String, val name: String, val isDir: Boolean, val size: Long)

    private fun listChildren(treeUri: Uri, parentDocId: String): List<SafEntry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE
        )
        val out = mutableListOf<SafEntry>()
        appContext.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext() && out.size < 2000) {
                val id = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val isDir = cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                val size = if (cursor.isNull(3)) -1L else cursor.getLong(3)
                out.add(SafEntry(id, name, isDir, size))
            }
        }
        return out
    }

    private fun findRelativeDoc(treeUri: Uri, startDocId: String, relativePath: String): String? {
        val parts = relativePath.split('/').filter { it.isNotEmpty() }
        var current = startDocId
        for ((idx, part) in parts.withIndex()) {
            val match = listChildren(treeUri, current).firstOrNull { it.name == part } ?: return null
            val expectDir = idx < parts.lastIndex
            if (match.isDir != expectDir) return null
            current = match.docId
        }
        return current
    }

    private fun readSmallText(treeUri: Uri, docId: String): String {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return appContext.contentResolver.openInputStream(uri)?.use { input ->
            val bytes = readBounded(input, 128 * 1024)
            bytes.decodeToString()
        } ?: error("Could not read backup manifest.")
    }

    private fun copyDocToFile(treeUri: Uri, docId: String, dest: File, expectedSize: Long) {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        var copied = 0L
        appContext.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output ->
                val buf = ByteArray(1024 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    copied += n
                }
                output.fd.sync()
            }
        } ?: error("Could not open backup file.")
        require(copied == expectedSize) { "Backup file size mismatch (expected $expectedSize, got $copied)." }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            require(out.size() + n <= maxBytes) { "Backup manifest too large." }
            out.write(buf, 0, n)
        }
    }

}
