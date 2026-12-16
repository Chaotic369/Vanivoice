package com.vani.app.executor

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap

/** F23: [CanvasPort] on the phone. */
class PhoneCanvas(private val service: AccessibilityService, private val drv: ScreenDriver) : CanvasPort {
    override suspend fun shot(): Shot {
        drv.pause(SETTLE_MS)
        val (w, h) = drv.screenSize()
        val (bmp, secure) = ScreenOcr.canvasShot(service)
        if (bmp == null) return if (secure) Shot.Secure else Shot.Unavailable
        val sized = if (bmp.width == w && bmp.height == h) bmp else Bitmap.createScaledBitmap(bmp, w, h, true)
        val px = IntArray(w * h)
        sized.getPixels(px, 0, w, 0, 0, w, h)
        return Shot.Ok(Picture(w, h, px))
    }

    override suspend fun stroke(points: List<Pair<Int, Int>>) = drv.strokeRuns(ShapePaths.runs(points))
    override suspend fun tap(x: Int, y: Int) = drv.tapAt(x, y)
    override suspend fun hasUndo() = drv.root()?.let(Canvases::undoButton) != null
    override suspend fun undo(): Boolean {
        val b = drv.root()?.let(Canvases::undoButton)?.bounds ?: return false
        return drv.tapAt(b.cx, b.cy)
    }

    private companion object { const val SETTLE_MS = 350L }
}
