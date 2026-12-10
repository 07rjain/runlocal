package app.pocket.local

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** Setup and extraction share the OCR process. No photos or recognized text are sent to the network. */
class OcrActivity : Activity() {
    private enum class Operation { DOWNLOAD, RECORD, READ, REMOVE }

    private lateinit var content: LinearLayout
    private var status = ""
    private var transcript = ""
    private var operation: Operation? = null
    private var cancelled: AtomicBoolean? = null
    private var pendingPhoto: File? = null
    private var stopRecording: AtomicBoolean? = null
    private var launchInput: String? = null
    private var statusView: TextView? = null
    private var ocrMode = LiteRtOcrMode.TEXT
    private val photoDirectory get() = File(cacheDir, "chat-camera")
    private val chatId get() = intent.getStringExtra(CHAT_ID)
    private val recipeId get() = intent.getStringExtra(RECIPE_ID)
    private val recognition by lazy { RecognitionEngine(applicationContext) }
    private val recipes by lazy { SpeechModelStore(applicationContext) }
    private val recipe by lazy { recipeId?.let { id -> recipes.recipes().firstOrNull { it.id == id } } }
    private val transcription get() = RecipeAdapter.forBackend(recipe?.backend.orEmpty())?.task == ModelTask.DICTATE
    private val isLiteRtOcr get() = recipe?.backend == RecipeAdapter.LITERT_OCR.backend
    private val processor get() = ProcessingBackend.fromPreference(intent.getStringExtra(BACKEND))
    private val modelReady get() = if (recipeId == null) MirageModel.supportedAbi && MirageModel.installed(this)
        else recipe?.let(recipes::installed) == true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingPhoto = savedInstanceState?.getString(PHOTO_FILE)
            ?.takeIf { File(it).name == it && it.startsWith("photo-") && it.endsWith(".jpg") }
            ?.let { File(photoDirectory, it) }
        ocrMode = LiteRtOcrMode.fromName(savedInstanceState?.getString(OCR_MODE) ?: intent.getStringExtra(OCR_MODE))
        show()
        if (savedInstanceState != null) return
        if (recipeId == null && intent.getBooleanExtra(START_DOWNLOAD, false) &&
            MirageModel.supportedAbi && !modelReady) download()
        else if (modelReady) launchInput = intent.getStringExtra(INPUT)
    }

    override fun onPostResume() {
        super.onPostResume()
        val input = launchInput ?: return
        launchInput = null
        when (input) {
            RecognitionInput.FILE.name -> chooseFile()
            RecognitionInput.CAMERA.name -> if (!transcription) takePhoto()
            RecognitionInput.RECORDING.name -> if (transcription) requestRecording()
            else -> Unit
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private fun message(value: String, size: Float = 15f, bold: Boolean = false): TextView {
        return TextView(this).apply {
            text = value
            textSize = size
            setTextColor(0xff222f27.toInt())
            setPadding(0, dp(5), 0, dp(8))
            if (bold) setTypeface(typeface, Typeface.BOLD)
            content.addView(this)
        }
    }

    private fun action(title: String, run: () -> Unit) {
        content.addView(Button(this).apply {
            text = title
            isAllCaps = false
            minHeight = dp(48)
            setOnClickListener { run() }
        })
    }

    private fun show() {
        val pad = dp(20)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val scroller = ScrollView(this).apply {
            clipToPadding = false
            setBackgroundColor(0xfff7f8f2.toInt())
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            addView(content)
        }
        setContentView(scroller)
        scroller.requestApplyInsets()
        message(recipe?.title ?: MirageModel.title, 26f, bold = true)
        message(when {
            transcription -> "Choose a mono 16-bit PCM WAV up to two minutes long. Transcription stays on this phone."
            isLiteRtOcr -> "Read text, tables, formulas, charts or seals offline (${processor.title})."
            recipe != null -> "Read printed text using the installed language pack."
            else -> "Read printed Latin-script text from a photo. The image is processed on this phone."
        })
        statusView = message(status, 14f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        val running = operation
        if (running != null) {
            content.addView(ProgressBar(this), LinearLayout.LayoutParams(dp(28), dp(28)))
            if (running == Operation.RECORD) action("Stop and transcribe") {
                if (stopRecording?.compareAndSet(false, true) == true) updateStatus("Finishing recording…")
            }
            if (running != Operation.REMOVE) action(if (running == Operation.DOWNLOAD) "Pause download" else "Cancel") {
                cancelled?.set(true)
                updateStatus(if (running == Operation.DOWNLOAD) "Pausing…" else "Cancelling…")
            }
            return
        }
        if (recipeId != null && recipe?.let(recipes::installed) != true) {
            message("Download this model in Models before using it.")
            action("Done") { finish() }
            return
        }
        if (recipeId == null && !MirageModel.supportedAbi) {
            message("Mirage requires an ARM64 Android build.")
            action("Done") { finish() }
            return
        }

        if (transcript.isNotEmpty()) {
            message("Extracted text", 17f, bold = true)
            message(transcript).setTextIsSelectable(true)
            if (chatId != null) action("Insert into chat draft") {
                setResult(RESULT_OK, Intent().putExtra(CHAT_ID, chatId).putExtra(TRANSCRIPT, transcript))
                finish()
            }
            action("Copy text") {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Extracted text", transcript))
                Toast.makeText(this, "Text copied.", Toast.LENGTH_SHORT).show()
            }
        }
        if (modelReady) {
            if (isLiteRtOcr) action("Mode: ${ocrMode.title}  ▾") { chooseOcrMode() }
            val source = if (transcription) "audio file" else "image"
            action(if (transcript.isEmpty()) "Choose an $source" else "Choose another $source") { chooseFile() }
            if (transcription) action("Record audio") { requestRecording() }
            else action("Take a photo") { takePhoto() }
            if (chatId == null && recipeId == null) action("Remove model") { confirmRemove() }
        } else {
            message("21.6 MB download · Apache-2.0 · experimental")
            action(if (MirageModel.hasPartial(this)) "Resume download" else "Download Mirage") { download() }
        }
        if (chatId == null) action("Model and license") {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(recipe?.modelUrl ?: MirageModel.modelUrl)))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "No browser is available to open the model page.", Toast.LENGTH_SHORT).show()
            }
        }
        action("Done") { finish() }
    }

    private fun updateStatus(message: String) {
        status = message
        statusView?.text = message
    }

    private fun download() {
        work(Operation.DOWNLOAD, "Downloading Mirage…", { cancel ->
            var lastUpdate = 0L
            val eta = DownloadEta()
            MirageModel.install(applicationContext, cancel::get) { bytes, verifying ->
                val now = SystemClock.elapsedRealtime()
                val remaining = if (verifying) null else eta.update(bytes, MirageModel.size, now)
                if (now - lastUpdate >= 300L) {
                    lastUpdate = now
                    val percent = (bytes * 100 / MirageModel.size).toInt()
                    runOnUiThread {
                        if (cancelled === cancel && !cancel.get() && !isFinishing && !isDestroyed) {
                            updateStatus(listOfNotNull(
                                if (verifying) "Verifying model… $percent%" else "Downloading Mirage… $percent%",
                                etaLabel(remaining)
                            ).joinToString("\n"))
                        }
                    }
                }
            }
        }) { status = "Mirage installed. Choose an image to read it offline." }
    }

    @Suppress("DEPRECATION")
    private fun chooseFile() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = if (transcription) "audio/*" else "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }, FILE_REQUEST)
        } catch (_: ActivityNotFoundException) {
            updateStatus("This phone has no file picker.")
        }
    }

    private fun photoUri(file: File): Uri = FileProvider.getUriForFile(this, "$packageName.chat-photo", file)

    @Suppress("DEPRECATION")
    private fun takePhoto() {
        if (pendingPhoto != null || operation != null) return
        try {
            check(photoDirectory.mkdirs() || photoDirectory.isDirectory) { "Could not create a temporary photo folder." }
            val file = File.createTempFile("photo-", ".jpg", photoDirectory)
            pendingPhoto = file
            val uri = photoUri(file)
            startActivityForResult(Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                clipData = ClipData.newRawUri("Chat photo", uri)
                addFlags(PHOTO_GRANTS)
            }, PHOTO_REQUEST)
        } catch (error: Exception) {
            pendingPhoto?.delete()
            pendingPhoto = null
            updateStatus(if (error is ActivityNotFoundException) "This phone has no camera app. Choose an image instead."
                else "Could not open the camera. Choose an image or try again.")
        }
    }

    private fun requestRecording() {
        if (!modelReady || !transcription || operation != null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startRecording()
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_PERMISSION)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != RECORD_PERMISSION) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRecording()
        else updateStatus("Allow microphone access to record audio, or choose a WAV file.")
    }

    private fun startRecording() {
        val spec = recipe ?: return
        if (operation != null || !transcription || !modelReady) return
        transcript = ""
        val stop = AtomicBoolean()
        stopRecording = stop
        work(Operation.RECORD, "Recording audio… Up to two minutes.", { cancel ->
            val audio = File.createTempFile("chat-recording-", ".wav", cacheDir)
            try {
                recordChatWav(audio, stop::get, cancel::get)
                val startedAt = SystemClock.elapsedRealtime()
                runOnUiThread {
                    if (cancelled === cancel && !cancel.get() && !isFinishing && !isDestroyed) {
                        operation = Operation.READ
                        status = "Transcribing on this phone…"
                        show()
                    }
                }
                val result = recognition.transcribeRecording(audio, spec, cancel, processor)
                result to startedAt
            } finally {
                audio.delete()
            }
        }) { (result, startedAt) -> showTranscript(result, startedAt) }
    }

    @Deprecated("Platform activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PHOTO_REQUEST) {
            val file = pendingPhoto ?: return
            pendingPhoto = null
            revokeUriPermission(photoUri(file), PHOTO_GRANTS)
            if (resultCode == RESULT_OK && file.length() > 0) recognize(Uri.fromFile(file), file)
            else {
                file.delete()
                if (resultCode == RESULT_OK) updateStatus("The camera did not save a photo. Try again.")
            }
        } else if (requestCode == FILE_REQUEST && resultCode == RESULT_OK) {
            data?.data?.let { recognize(it) }
        }
    }

    private fun recognize(uri: Uri, ownedFile: File? = null) {
        if (operation != null) {
            ownedFile?.delete()
            return
        }
        transcript = ""
        val startedAt = SystemClock.elapsedRealtime()
        val spec = recipe
        val audio = transcription
        val mode = ocrMode
        val label = when {
            audio -> "Transcribing on this phone…"
            isLiteRtOcr -> "Reading image on this phone (${mode.title.lowercase()})…"
            else -> "Reading image on this phone…"
        }
        work(Operation.READ, label, { cancel ->
            try {
                if (audio) recognition.transcribe(uri, checkNotNull(spec), cancel, processor)
                else recognition.readImage(uri, cancel, spec, processor, mode)
            } finally {
                ownedFile?.delete()
            }
        }) { result -> showTranscript(result, startedAt) }
    }

    private fun showTranscript(result: String, startedAt: Long) {
        transcript = result
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        ModelTimings(this).record(recipe?.id ?: "mirage", elapsed)
        status = when {
            result.isNotBlank() -> "Ready in ${seconds(elapsed.toDouble())}. Check the text before using it."
            transcription -> "No speech was recognized."
            else -> "No readable text found. Try a sharper photo or crop closer to the text."
        }
    }

    private fun confirmRemove() {
        AlertDialog.Builder(this)
            .setTitle("Remove Mirage?")
            .setMessage("RunLocal will remove its downloaded copy of the model. Your photos and chat drafts are kept.")
            .setNegativeButton("Keep", null)
            .setPositiveButton("Remove") { _, _ ->
                work(Operation.REMOVE, "Removing Mirage…", { MirageModel.remove(applicationContext) }) {
                    transcript = ""
                    status = "Mirage removed."
                }
            }.show()
    }

    private fun <T> work(kind: Operation, initialStatus: String, task: (AtomicBoolean) -> T, success: (T) -> Unit) {
        if (operation != null) return
        val cancel = AtomicBoolean()
        cancelled = cancel
        operation = kind
        status = initialStatus
        show()
        recognitionWorker.execute {
            val result = runCatching { task(cancel) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                cancelled = null
                stopRecording = null
                operation = null
                if (cancel.get() || result.exceptionOrNull() is CancellationException) {
                    status = if (kind == Operation.DOWNLOAD) "Download paused." else "Cancelled."
                } else {
                    result.onSuccess(success).onFailure {
                        status = it.message ?: "The model could not finish. Try again."
                    }
                }
                show()
            }
        }
    }

    override fun onStop() {
        if (operation != Operation.REMOVE) cancelled?.set(true)
        super.onStop()
    }

    private fun chooseOcrMode() {
        val modes = LiteRtOcrMode.entries
        AlertDialog.Builder(this)
            .setTitle("OCR mode")
            .setSingleChoiceItems(modes.map { it.title }.toTypedArray(), modes.indexOf(ocrMode)) { dialog, index ->
                ocrMode = modes[index]
                dialog.dismiss()
                show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        pendingPhoto?.let { outState.putString(PHOTO_FILE, it.name) }
        outState.putString(OCR_MODE, ocrMode.name)
    }

    override fun onDestroy() {
        recognitionWorker.execute { runCatching { recognition.close() } }
        if (isFinishing) pendingPhoto?.let {
            revokeUriPermission(photoUri(it), PHOTO_GRANTS)
            it.delete()
        }
        super.onDestroy()
    }

    companion object {
        const val REQUEST = 320
        const val CHAT_ID = "ocr_chat_id"
        const val START_DOWNLOAD = "ocr_start_download"
        const val RECIPE_ID = "recognition_recipe_id"
        const val INPUT = "recognition_input"
        const val BACKEND = "recognition_backend"
        const val OCR_MODE = "recognition_ocr_mode"
        const val TRANSCRIPT = "ocr_transcript"
        private const val FILE_REQUEST = 321
        private const val PHOTO_REQUEST = 322
        private const val RECORD_PERMISSION = 323
        private const val PHOTO_FILE = "pending_chat_photo"
        private const val PHOTO_GRANTS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}
