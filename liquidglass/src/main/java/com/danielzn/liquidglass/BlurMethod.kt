package com.danielzn.liquidglass

/** Kept so that existing code compiles: one kernel, faster than all of these were, now does every blur. */
enum class BlurMethod { BOX_BLUR, BOX_BLUR_CPP, IIR_GAUSSIAN, IIR_GAUSSIAN_NEON, BOX3, SMART, DOWNSAMPLE }
