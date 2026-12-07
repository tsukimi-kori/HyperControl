package com.cinexaft.hypercontrol.hook.systemui

/** Derived only from the host's outline and alpha, including its release/rebound frames. */
internal data class IslandPullDownFrame(val scale: Float, val blurRadius: Int) {
    companion object {
        const val MAX_SCALE = 1.6f
        const val MAX_BLUR = 40
        private const val BLUR_STEP = 2
        private const val EPSILON = 0.001f

        /** Null means rest/invalid geometry: restore the captured native state. */
        fun of(restHeight: Int, outlineHeight: Int, alpha: Float, blurSupported: Boolean): IslandPullDownFrame? {
            if (restHeight <= 0 || outlineHeight <= 0 || !alpha.isFinite()) return null
            val scale = (outlineHeight.toFloat() / restHeight).coerceIn(1f, MAX_SCALE)
            val progress = (1f - alpha).coerceIn(0f, 1f)
            if (scale <= 1f + EPSILON && progress <= EPSILON) return null
            val blur = if (blurSupported) (MAX_BLUR * progress).toInt() / BLUR_STEP * BLUR_STEP else 0
            return IslandPullDownFrame(scale, blur)
        }
    }
}
