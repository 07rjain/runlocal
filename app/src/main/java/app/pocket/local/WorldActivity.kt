package app.pocket.local

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Interactive local world-model player running in an isolated `:world` process.
 * One serial native worker owns session open, seed loading, frame stepping and close.
 */
class WorldActivity : Activity() {
    private val ink = 0xff222f27.toInt()
    private val green = 0xff335942.toInt()
    private val paper = 0xfff6f4ef.toInt()
    private val pale = 0xffe9eee0.toInt()
    private val muted = 0xff6f7970.toInt()
    private val line = 0xffdde2d8.toInt()
    private val darkCanvas = 0xff111513.toInt()

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "runlocal-world") }
    private val generation = AtomicInteger(0)
    private val playing = AtomicBoolean(false)
    private val stepping = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)

    // Current control state shared safely between UI touch/key input and the serial worker.
    private val touchAction = AtomicReference(WorldAction())
    private val keySteer = AtomicReference(0f)
    private val keyPitch = AtomicReference(0f)
    private val keyBoost = AtomicReference(0f)
    private val keyStrafe = AtomicReference(0f)
    private val touchBoost = AtomicReference(0f)
    private val touchStrafe = AtomicReference(0f)

    // Accessed only on `worker`.
    private var session: TinyRealmWorldSession? = null
    private val workerPixels = IntArray(WorldModelCatalog.FRAME_SIZE * WorldModelCatalog.FRAME_SIZE)

    // Accessed only on UI thread.
    private val frameBitmap = Bitmap.createBitmap(
        WorldModelCatalog.FRAME_SIZE,
        WorldModelCatalog.FRAME_SIZE,
        Bitmap.Config.ARGB_8888
    )
    private val uiPixels = IntArray(WorldModelCatalog.FRAME_SIZE * WorldModelCatalog.FRAME_SIZE)
    private var recipe: SpeechModelSpec? = null
    private var modelDir: File? = null
    private var backend: ProcessingBackend = ProcessingBackend.CPU
    private var currentPreset: WorldPreset = WorldModelCatalog.presets.first()
    private var frameCount = 0
    private var lastFrameMs: Float? = null

    private lateinit var canvasView: ImageView
    private lateinit var overlayBox: LinearLayout
    private lateinit var overlaySpinner: ProgressBar
    private lateinit var overlayTitle: TextView
    private lateinit var overlayDetail: TextView
    private lateinit var overlayCpuButton: TextView
    private lateinit var statsView: TextView
    private lateinit var processorChip: TextView
    private lateinit var playButton: TextView
    private lateinit var stepButton: TextView
    private lateinit var resetButton: TextView
    private val worldChips = mutableListOf<TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val recipes = SpeechModelStore(applicationContext)
        val id = intent.getStringExtra(RECIPE_ID)
        recipe = id?.let { target -> recipes.recipes().firstOrNull { it.id == target } }
        backend = ProcessingBackend.fromPreference(intent.getStringExtra(BACKEND))
        currentPreset = WorldModelCatalog.presets.getOrElse(
            savedInstanceState?.getInt(STATE_WORLD, 0) ?: 0
        ) { WorldModelCatalog.presets.first() }
        if (savedInstanceState != null) {
            backend = ProcessingBackend.fromPreference(savedInstanceState.getString(STATE_BACKEND, backend.name))
        }

        buildUi()

        val spec = recipe
        if (spec == null || !recipes.installed(spec)) {
            showOverlay("Model not installed", "Download TinyRealm-45M in Models before opening it.", loading = false, showCpuSwitch = false)
            return
        }
        modelDir = recipes.modelDirectory(spec)
        openSessionAndSeed(autoPlay = true)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun rounded(color: Int, radiusDp: Int, strokeColor: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(1), strokeColor)
        }

    private fun buildUi() {
        val padH = dp(14)
        val padTop = dp(12)
        val padBottom = dp(14)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(paper)
            setPadding(padH, padTop, padH, padBottom)
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(padH + bars.left, padTop + bars.top, padH + bars.right, padBottom + bars.bottom)
                insets
            }
        }

        // Top bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = recipe?.title ?: "TinyRealm-45M"
            textSize = 18f
            setTextColor(ink)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        statsView = TextView(this).apply {
            text = "Preparing local world model…"
            textSize = 12f
            setTextColor(muted)
        }
        titleCol.addView(statsView)
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))

        processorChip = pillButton(backend.title, primary = false) {
            toggleProcessor()
        }
        topBar.addView(processorChip, LinearLayout.LayoutParams(-2, dp(40)).apply { marginEnd = dp(8) })
        topBar.addView(pillButton("Done", primary = false) { finish() }, LinearLayout.LayoutParams(-2, dp(40)))
        root.addView(topBar, LinearLayout.LayoutParams(-1, -2))

        // World selector chips
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        worldChips.clear()
        WorldModelCatalog.presets.forEach { preset ->
            val chip = TextView(this).apply {
                text = preset.title
                textSize = 13f
                gravity = Gravity.CENTER
                minHeight = dp(40)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                isClickable = true
                isFocusable = true
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setOnClickListener { selectWorld(preset) }
            }
            worldChips.add(chip)
            chipRow.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        }
        root.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        updateWorldChipStyles()

        // Square world viewport
        val viewportContainer = FrameLayout(this).apply {
            background = rounded(darkCanvas, 18)
            clipToOutline = true
        }
        canvasView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(darkCanvas)
            setImageBitmap(frameBitmap)
            contentDescription = "Live world model frame"
        }
        viewportContainer.addView(canvasView, FrameLayout.LayoutParams(-1, -1))

        overlayBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(0xcc111513.toInt())
        }
        overlaySpinner = ProgressBar(this)
        overlayBox.addView(overlaySpinner, LinearLayout.LayoutParams(dp(36), dp(36)))
        overlayTitle = TextView(this).apply {
            text = "Loading TinyRealm-45M…"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, dp(12), 0, dp(4))
        }
        overlayBox.addView(overlayTitle)
        overlayDetail = TextView(this).apply {
            text = "Preparing on-device ONNX Runtime session"
            textSize = 13f
            setTextColor(0xffd0d7d2.toInt())
            gravity = Gravity.CENTER
        }
        overlayBox.addView(overlayDetail)
        overlayCpuButton = pillButton("Switch to CPU only", primary = true) {
            switchProcessorTo(ProcessingBackend.CPU)
        }.apply { visibility = View.GONE }
        overlayBox.addView(overlayCpuButton, LinearLayout.LayoutParams(-2, dp(44)).apply { topMargin = dp(14) })
        viewportContainer.addView(overlayBox, FrameLayout.LayoutParams(-1, -1))

        root.addView(viewportContainer, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(10)
            bottomMargin = dp(12)
        })

        // Controls deck: steering pad on the left, playback + action buttons on the right
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pad = SteeringPadView { steer, pitch ->
            touchAction.set(WorldAction(steer = steer, pitch = pitch))
        }
        controls.addView(pad, LinearLayout.LayoutParams(dp(148), dp(148)).apply { marginEnd = dp(12) })

        val buttonCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        playButton = pillButton("Pause", primary = true) { togglePlay() }
        stepButton = pillButton("Step +1", primary = false) { requestSingleStep() }
        row1.addView(playButton, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(8) })
        row1.addView(stepButton, LinearLayout.LayoutParams(0, dp(46), 1f))
        buttonCol.addView(row1, LinearLayout.LayoutParams(-1, -2))

        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val boostBtn = holdButton("Boost") { held -> touchBoost.set(if (held) 1f else 0f) }
        resetButton = pillButton("Reset", primary = false) { reloadCurrentSeed() }
        row2.addView(boostBtn, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) })
        row2.addView(resetButton, LinearLayout.LayoutParams(0, dp(44), 1f))
        buttonCol.addView(row2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val strafeL = holdButton("◀ Strafe") { held -> touchStrafe.set(if (held) -1f else 0f) }
        val strafeR = holdButton("Strafe ▶") { held -> touchStrafe.set(if (held) 1f else 0f) }
        row3.addView(strafeL, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(8) })
        row3.addView(strafeR, LinearLayout.LayoutParams(0, dp(42), 1f))
        buttonCol.addView(row3, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        controls.addView(buttonCol, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(controls, LinearLayout.LayoutParams(-1, -2))

        root.addView(TextView(this).apply {
            text = "Drag the pad to steer and climb/dive. Runs 100% offline; reset if the path drifts."
            textSize = 11f
            setTextColor(muted)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        setContentView(root)
        root.requestApplyInsets()
    }

    private fun pillButton(label: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setTextColor(if (primary) Color.WHITE else ink)
            background = rounded(if (primary) green else Color.WHITE, 14, if (primary) null else line)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun holdButton(label: String, onHeld: (Boolean) -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setTextColor(ink)
            background = rounded(pale, 14, line)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            isClickable = true
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        view.background = rounded(green, 14)
                        (view as TextView).setTextColor(Color.WHITE)
                        onHeld(true)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.background = rounded(pale, 14, line)
                        (view as TextView).setTextColor(ink)
                        onHeld(false)
                        true
                    }
                    else -> false
                }
            }
        }

    private fun updateWorldChipStyles() {
        worldChips.forEachIndexed { index, chip ->
            val selected = index == currentPreset.index
            chip.background = rounded(if (selected) green else pale, 20)
            chip.setTextColor(if (selected) Color.WHITE else green)
        }
    }

    private fun showOverlay(title: String, detail: String, loading: Boolean, showCpuSwitch: Boolean) {
        overlayTitle.text = title
        overlayDetail.text = detail
        overlaySpinner.visibility = if (loading) View.VISIBLE else View.GONE
        overlayCpuButton.visibility = if (showCpuSwitch) View.VISIBLE else View.GONE
        overlayBox.visibility = View.VISIBLE
    }

    private fun hideOverlay() {
        overlayBox.visibility = View.GONE
    }

    private fun updateControlsUi() {
        val isPlaying = playing.get()
        playButton.text = if (isPlaying) "Pause" else "Play"
        playButton.background = rounded(if (isPlaying) green else pale, 14, if (isPlaying) null else line)
        playButton.setTextColor(if (isPlaying) Color.WHITE else green)
        processorChip.text = if (backend == ProcessingBackend.GPU) "GPU" else "CPU"
        val ms = lastFrameMs
        statsView.text = if (ms != null && ms > 0f) {
            val fps = 1000f / ms
            String.format(
                Locale.US,
                "%s · %s · %.0f ms (%.1f fps) · #%d",
                currentPreset.shortTitle,
                backend.title,
                ms,
                fps,
                frameCount
            )
        } else {
            "${currentPreset.shortTitle} · ${backend.title} · 256×256"
        }
    }

    private fun currentAction(): WorldAction {
        val t = touchAction.get()
        val steer = (t.steer + keySteer.get()).coerceIn(-1f, 1f)
        val pitch = (t.pitch + keyPitch.get()).coerceIn(-1f, 1f)
        val boost = maxOf(touchBoost.get(), keyBoost.get())
        val strafe = (touchStrafe.get() + keyStrafe.get()).coerceIn(-1f, 1f)
        return WorldAction(
            steer = steer,
            pitch = pitch,
            throttle = WorldModelCatalog.DEFAULT_THROTTLE,
            boost = boost,
            strafe = strafe
        )
    }

    private fun toggleProcessor() {
        val next = if (backend == ProcessingBackend.CPU) ProcessingBackend.GPU else ProcessingBackend.CPU
        switchProcessorTo(next)
    }

    private fun switchProcessorTo(target: ProcessingBackend) {
        if (target == backend && overlayBox.visibility != View.VISIBLE) return
        backend = target
        recipe?.let { writeProcessorPreference(applicationContext, "world:${it.id}", target) }
        updateControlsUi()
        openSessionAndSeed(autoPlay = true)
    }

    private fun selectWorld(preset: WorldPreset) {
        if (preset == currentPreset && frameCount > 0) return
        currentPreset = preset
        updateWorldChipStyles()
        reloadCurrentSeed()
    }

    private fun togglePlay() {
        val nowPlaying = !playing.get()
        playing.set(nowPlaying)
        updateControlsUi()
        if (nowPlaying) scheduleNextStep(generation.get())
    }

    private fun requestSingleStep() {
        playing.set(false)
        updateControlsUi()
        scheduleNextStep(generation.get(), singleStep = true)
    }

    private fun openSessionAndSeed(autoPlay: Boolean) {
        val dir = modelDir ?: return
        val gen = generation.incrementAndGet()
        playing.set(false)
        stepping.set(false)
        frameCount = 0
        lastFrameMs = null
        updateControlsUi()
        showOverlay(
            "Loading TinyRealm-45M…",
            "Initializing ${backend.title} (${currentPreset.title})",
            loading = true,
            showCpuSwitch = false
        )

        val chosenBackend = backend
        val chosenPreset = currentPreset
        worker.execute {
            runCatching { session?.close() }
            session = null
            if (destroyed.get() || gen != generation.get()) return@execute

            val opened = runCatching {
                val modelFile = WorldModelCatalog.modelFile(dir)
                val seedFile = WorldModelCatalog.seedFile(dir, chosenPreset)
                val s = TinyRealmWorldSession(modelFile, optimalCpuThreads(min = 2, max = 6), chosenBackend)
                try {
                    s.loadSeed(seedFile)
                } catch (e: Throwable) {
                    runCatching { s.close() }
                    throw e
                }
                s
            }
            if (destroyed.get() || gen != generation.get()) {
                opened.onSuccess { runCatching { it.close() } }
                return@execute
            }
            opened.onSuccess { session = it }
            runOnUiThread {
                if (destroyed.get() || gen != generation.get()) return@runOnUiThread
                opened.onSuccess {
                    hideOverlay()
                    playing.set(autoPlay)
                    updateControlsUi()
                    scheduleNextStep(gen, singleStep = !autoPlay)
                }.onFailure { error ->
                    val detail = error.message ?: "Could not open world model."
                    showOverlay(
                        if (chosenBackend == ProcessingBackend.GPU) "GPU / NNAPI could not start" else "Could not open world model",
                        detail,
                        loading = false,
                        showCpuSwitch = chosenBackend == ProcessingBackend.GPU
                    )
                }
            }
        }
    }

    private fun reloadCurrentSeed() {
        val dir = modelDir ?: return
        val gen = generation.incrementAndGet()
        val wasPlaying = playing.get()
        playing.set(false)
        stepping.set(false)
        frameCount = 0
        lastFrameMs = null
        updateControlsUi()
        showOverlay("Loading ${currentPreset.title}…", "Resetting 16-frame world memory", loading = true, showCpuSwitch = false)

        val chosenPreset = currentPreset
        worker.execute {
            if (destroyed.get() || gen != generation.get()) return@execute
            val active = session
            if (active == null) {
                runOnUiThread { if (!destroyed.get() && gen == generation.get()) openSessionAndSeed(autoPlay = true) }
                return@execute
            }
            val result = runCatching { active.loadSeed(WorldModelCatalog.seedFile(dir, chosenPreset)) }
            runOnUiThread {
                if (destroyed.get() || gen != generation.get()) return@runOnUiThread
                result.onSuccess {
                    hideOverlay()
                    playing.set(wasPlaying)
                    updateControlsUi()
                    scheduleNextStep(gen, singleStep = !wasPlaying)
                }.onFailure { error ->
                    showOverlay("Could not load world seed", error.message ?: "Missing seed file.", loading = false, showCpuSwitch = false)
                }
            }
        }
    }

    private fun scheduleNextStep(gen: Int, singleStep: Boolean = false) {
        if (destroyed.get() || gen != generation.get()) return
        if (!singleStep && !playing.get()) return
        if (!stepping.compareAndSet(false, true)) return

        val action = currentAction()
        worker.execute {
            if (destroyed.get() || gen != generation.get()) {
                stepping.set(false)
                return@execute
            }
            val active = session
            if (active == null) {
                stepping.set(false)
                return@execute
            }
            val result = runCatching { active.step(action, workerPixels) }
            if (result.isSuccess) {
                synchronized(uiPixels) {
                    System.arraycopy(workerPixels, 0, uiPixels, 0, workerPixels.size)
                }
            }
            stepping.set(false)
            runOnUiThread {
                if (destroyed.get() || gen != generation.get()) return@runOnUiThread
                result.onSuccess { elapsedMs ->
                    synchronized(uiPixels) {
                        frameBitmap.setPixels(
                            uiPixels, 0, WorldModelCatalog.FRAME_SIZE,
                            0, 0, WorldModelCatalog.FRAME_SIZE, WorldModelCatalog.FRAME_SIZE
                        )
                    }
                    canvasView.invalidate()
                    frameCount += 1
                    lastFrameMs = elapsedMs
                    if (frameCount == 1 || frameCount % 10 == 0) {
                        recipe?.let { ModelTimings(applicationContext).record(it.id, elapsedMs.roundToInt().toLong().coerceAtLeast(1L)) }
                    }
                    updateControlsUi()
                    if (playing.get() && gen == generation.get()) {
                        scheduleNextStep(gen)
                    }
                }.onFailure { error ->
                    playing.set(false)
                    updateControlsUi()
                    val detail = error.message ?: "World inference failed."
                    showOverlay(
                        if (backend == ProcessingBackend.GPU) "GPU / NNAPI inference failed" else "Inference failed",
                        detail,
                        loading = false,
                        showCpuSwitch = backend == ProcessingBackend.GPU
                    )
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_DPAD_LEFT -> { keySteer.set(-1f); return true }
            KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_DPAD_RIGHT -> { keySteer.set(1f); return true }
            KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_DPAD_UP -> { keyPitch.set(1f); return true }
            KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_DPAD_DOWN -> { keyPitch.set(-1f); return true }
            KeyEvent.KEYCODE_Q -> { keyStrafe.set(-1f); return true }
            KeyEvent.KEYCODE_E -> { keyStrafe.set(1f); return true }
            KeyEvent.KEYCODE_SPACE -> { keyBoost.set(1f); return true }
            KeyEvent.KEYCODE_R -> { reloadCurrentSeed(); return true }
            KeyEvent.KEYCODE_1 -> { selectWorld(WorldModelCatalog.presets[0]); return true }
            KeyEvent.KEYCODE_2 -> { selectWorld(WorldModelCatalog.presets[1]); return true }
            KeyEvent.KEYCODE_3 -> { selectWorld(WorldModelCatalog.presets[2]); return true }
            KeyEvent.KEYCODE_4 -> { selectWorld(WorldModelCatalog.presets[3]); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                keySteer.set(0f); return true
            }
            KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_DPAD_DOWN -> {
                keyPitch.set(0f); return true
            }
            KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_E -> { keyStrafe.set(0f); return true }
            KeyEvent.KEYCODE_SPACE -> { keyBoost.set(0f); return true }
        }
        return super.onKeyUp(keyCode, event)
    }

    override fun onPause() {
        super.onPause()
        playing.set(false)
        touchAction.set(WorldAction())
        touchBoost.set(0f)
        touchStrafe.set(0f)
        updateControlsUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_WORLD, currentPreset.index)
        outState.putString(STATE_BACKEND, backend.name)
    }

    override fun onDestroy() {
        destroyed.set(true)
        generation.incrementAndGet()
        playing.set(false)
        worker.execute {
            runCatching { session?.close() }
            session = null
        }
        worker.shutdown()
        super.onDestroy()
    }

    private inner class SteeringPadView(
        private val onChange: (steer: Float, pitch: Float) -> Unit
    ) : View(this@WorldActivity) {
        private var nx = 0f
        private var ny = 0f
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = line; style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat()
        }
        private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = pale; style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat()
        }
        private val puckPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = green }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = muted; textSize = dp(10).toFloat(); textAlign = Paint.Align.CENTER
        }

        init {
            contentDescription = "Steering pad. Drag left or right to steer, up to climb, down to dive."
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val radius = (minOf(width, height) / 2f) - dp(4)
            canvas.drawCircle(cx, cy, radius, bgPaint)
            canvas.drawCircle(cx, cy, radius, ringPaint)
            canvas.drawLine(cx - radius * 0.7f, cy, cx + radius * 0.7f, cy, guidePaint)
            canvas.drawLine(cx, cy - radius * 0.7f, cx, cy + radius * 0.7f, guidePaint)
            canvas.drawText("CLIMB", cx, cy - radius + dp(14), labelPaint)
            canvas.drawText("DIVE", cx, cy + radius - dp(6), labelPaint)
            val travel = radius * 0.65f
            canvas.drawCircle(cx + nx * travel, cy - ny * travel, dp(20).toFloat(), puckPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val cx = width / 2f
                    val cy = height / 2f
                    val travel = (minOf(width, height) / 2f - dp(4)) * 0.65f
                    if (travel > 1f) {
                        var dx = (event.x - cx) / travel
                        var dy = (cy - event.y) / travel
                        val mag = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        if (mag > 1f) {
                            dx /= mag
                            dy /= mag
                        }
                        nx = dx.coerceIn(-1f, 1f)
                        ny = dy.coerceIn(-1f, 1f)
                        onChange(nx, ny)
                        invalidate()
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    nx = 0f
                    ny = 0f
                    onChange(0f, 0f)
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    companion object {
        const val RECIPE_ID = "world_recipe_id"
        const val BACKEND = "world_backend"
        private const val STATE_WORLD = "world_preset"
        private const val STATE_BACKEND = "world_backend_state"
    }
}
