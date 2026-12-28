package com.hebi.dualtouch

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import com.hebi.dualtouch.core.ReplayPart
import com.hebi.dualtouch.core.TapPoint
import com.hebi.dualtouch.core.focusFirst

/** Keep each continuation paired with the same logical pointer even when focus changes pointer order. */
internal class DragStrokes(
    private val tracks: List<List<TapPoint>>,
    private val replicaFocused: Boolean,
) {
    var previous = emptyList<GestureDescription.StrokeDescription>()
        private set
    var markerPath: Path? = null
        private set

    fun description(p: ReplayPart, more: Boolean): GestureDescription {
        val builder = GestureDescription.Builder()
        previous = tracks.mapIndexed { pointer, pixels ->
            val path = Path().apply {
                moveTo(pixels[p.first].x, pixels[p.first].y)
                for (i in p.first + 1..p.last) lineTo(pixels[i].x, pixels[i].y)
            }
            if (pointer == 1) markerPath = path
            val stroke = if (previous.isEmpty()) GestureDescription.StrokeDescription(path, 0L, p.duration, more)
                else previous[pointer].continueStroke(path, 0L, p.duration, more)
            stroke
        }
        previous.focusFirst(replicaFocused).forEach { builder.addStroke(it) }
        return builder.build()
    }
}
