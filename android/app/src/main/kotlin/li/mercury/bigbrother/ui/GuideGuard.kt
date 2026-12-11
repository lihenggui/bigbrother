/*
 * Copyright (C) 2026 Mercury Li
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 3 as
 * published by the Free Software Foundation.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package li.mercury.bigbrother.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.RenderVectorGroup
import androidx.compose.ui.graphics.vector.VectorConfig
import androidx.compose.ui.graphics.vector.VectorPainter
import androidx.compose.ui.graphics.vector.VectorProperty
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.util.lerp
import li.mercury.bigbrother.R

/**
 * The guard, drawn from the splash icon's vector drawable with its named groups driven by the guide's springs: the
 * camera frames him in the medallion, the arms flex from fists-in to raised, the head and glasses follow his gaze, and
 * the glasses glint when the beam locks on. On first launch he starts as the splash icon's last frame, launcher
 * backdrop and all.
 */
@Composable
internal fun rememberGuardPainter(motion: GuideMotion): VectorPainter {
    val image = ImageVector.vectorResource(R.drawable.guard)
    val configs = remember(motion) { guardConfigs(motion) }
    return rememberVectorPainter(
        defaultWidth = image.defaultWidth,
        defaultHeight = image.defaultHeight,
        viewportWidth = image.viewportWidth,
        viewportHeight = image.viewportHeight,
        name = image.name,
        autoMirror = false,
    ) { _, _ -> RenderVectorGroup(image.root, configs) }
}

private fun guardConfigs(motion: GuideMotion): Map<String, VectorConfig> {
    val left = { motion.flexLeft.value }
    val right = { motion.flexRight.value }
    // The splash icon's pose, held until the medallion is in place.
    val splash = { 1 - motion.hand.value }
    val backdrop = { 1 - motion.reveal.value.coerceIn(0f, 1f) }
    // Once docked, he watches the timeline.
    val gazeX = { lerp(motion.gazeX.value, 0.55f, motion.frame().look) }
    val gazeY = { lerp(motion.gazeY.value, 0.8f, motion.frame().look) }
    return mapOf(
        "backdrop_fill" to AlphaConfig(backdrop),
        "backdrop_rays" to AlphaConfig(backdrop),
        "camera" to GroupConfig(
            scaleX = { motion.frame().cameraScale },
            scaleY = { motion.frame().cameraScale },
            translateX = { motion.frame().cameraX - GuardFraming.PIVOT_X },
            translateY = { motion.frame().cameraY - GuardFraming.PIVOT_Y },
        ),
        // The guide only ever shows the rigged arms.
        "crossed" to GroupConfig(scaleX = { 0f }),
        "flex" to GroupConfig(scaleX = { 1f }),
        "left_arm" to GroupConfig(rotation = { lerp(43f, 0f, left()) + SplashGuard.ARM * splash() }),
        "left_forearm" to GroupConfig(rotation = { lerp(-69f, 0f, left()) + SplashGuard.FOREARM * splash() }),
        "right_arm" to GroupConfig(rotation = { lerp(43f, 0f, right()) + SplashGuard.ARM * splash() }),
        "right_forearm" to GroupConfig(rotation = { lerp(-69f, 0f, right()) + SplashGuard.FOREARM * splash() }),
        "chest" to GroupConfig(scaleX = { lerp(0.96f, 1f, left().coerceAtMost(1f)) }),
        "head" to GroupConfig(rotation = { gazeX() * 5 }, translateX = { gazeX() * 0.7f }, translateY = { gazeY() * 0.5f }),
        "glasses" to GroupConfig(translateX = { gazeX() * 1.6f }, translateY = { gazeY() }),
        "glint" to GlintConfig(glint = { motion.glint.value.coerceIn(0f, 1f) }, splash = { splash().coerceIn(0f, 1f) }),
    )
}

private class GroupConfig(
    private val rotation: (() -> Float)? = null,
    private val scaleX: (() -> Float)? = null,
    private val scaleY: (() -> Float)? = null,
    private val translateX: (() -> Float)? = null,
    private val translateY: (() -> Float)? = null,
) : VectorConfig {
    @Suppress("UNCHECKED_CAST")
    override fun <T> getOrDefault(property: VectorProperty<T>, defaultValue: T): T {
        val value = when (property) {
            VectorProperty.Rotation -> rotation
            VectorProperty.ScaleX -> scaleX
            VectorProperty.ScaleY -> scaleY
            VectorProperty.TranslateX -> translateX
            VectorProperty.TranslateY -> translateY
            else -> null
        }
        return value?.invoke() as T? ?: defaultValue
    }
}

/** Scales a path's own fill alpha. */
private class AlphaConfig(private val alpha: () -> Float) : VectorConfig {
    @Suppress("UNCHECKED_CAST")
    override fun <T> getOrDefault(property: VectorProperty<T>, defaultValue: T): T = when (property) {
        VectorProperty.FillAlpha -> ((defaultValue as Float) * alpha()) as T
        else -> defaultValue
    }
}

private class GlintConfig(private val glint: () -> Float, private val splash: () -> Float) : VectorConfig {
    @Suppress("UNCHECKED_CAST")
    override fun <T> getOrDefault(property: VectorProperty<T>, defaultValue: T): T = when (property) {
        VectorProperty.StrokeAlpha -> (lerp(0.6f, SplashGuard.GLINT_ALPHA, splash()) + 0.4f * glint()) as T
        VectorProperty.StrokeLineWidth -> (1.3f + 0.9f * glint()) as T
        else -> defaultValue
    }
}
