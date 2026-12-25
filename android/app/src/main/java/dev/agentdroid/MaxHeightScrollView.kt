package dev.agentdroid

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/**
 * Pure platform ScrollView capped to an explicit maximum height in pixels so long risk
 * confirmation details remain scrollable without pushing action buttons off-screen.
 */
class MaxHeightScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ScrollView(context, attrs, defStyleAttr) {

    var maxHeightPx: Int = Int.MAX_VALUE
        set(value) {
            val normalized = value.coerceAtLeast(0)
            if (field != normalized) {
                field = normalized
                requestLayout()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cappedHeightSpec = if (maxHeightPx < Int.MAX_VALUE) {
            val incomingSize = MeasureSpec.getSize(heightMeasureSpec)
            val incomingMode = MeasureSpec.getMode(heightMeasureSpec)
            val limit = if (incomingMode == MeasureSpec.UNSPECIFIED) {
                maxHeightPx
            } else {
                minOf(maxHeightPx, incomingSize)
            }
            MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST)
        } else {
            heightMeasureSpec
        }
        super.onMeasure(widthMeasureSpec, cappedHeightSpec)
    }
}
