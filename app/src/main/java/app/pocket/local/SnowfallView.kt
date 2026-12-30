package app.pocket.local

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.provider.Settings
import android.view.View
import kotlin.math.sin
import kotlin.random.Random

/**
 * Decorative snowfall behind the Nightly app's update settings. Drawing stops when the view
 * is hidden or detached and never animates when system animations are disabled, so it costs
 * nothing during inference or for accessibility.
 */
internal class SnowfallView(context: Context) : View(context) {
    private class Flake(
        var x: Float, var y: Float, val radius: Float,
        val speed: Float, val sway: Float, var phase: Float, val alpha: Int
    )

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.WHITE }
    private val animationsEnabled by lazy {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
    }
    private var flakes: List<Flake> = emptyList()

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        if (width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val random = Random(System.nanoTime())
        flakes = List(COUNT) {
            Flake(
                x = random.nextFloat() * width,
                y = random.nextFloat() * height,
                radius = density * (1.1f + random.nextFloat() * 2.2f),
                speed = density * (0.5f + random.nextFloat() * 1.0f),
                sway = density * (0.15f + random.nextFloat() * 0.4f),
                phase = random.nextFloat() * 6.2831853f,
                alpha = 100 + random.nextInt(155)
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        val animate = animationsEnabled
        for (flake in flakes) {
            paint.alpha = flake.alpha
            canvas.drawCircle(flake.x, flake.y, flake.radius, paint)
            if (!animate) continue
            flake.y += flake.speed
            flake.phase += 0.017f
            flake.x += sin(flake.phase) * flake.sway
            if (flake.y - flake.radius > height) flake.y = -flake.radius
            if (flake.x < -flake.radius * 2) flake.x = width + flake.radius
            else if (flake.x > width + flake.radius * 2) flake.x = -flake.radius
        }
        if (animate && isShown) postInvalidateOnAnimation()
    }

    private companion object { const val COUNT = 42 }
}
