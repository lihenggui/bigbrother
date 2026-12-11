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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/** The splash icon, the launcher icon and the guide draw one guard; these read their XML as the build ships it. */
class SplashIconTest {
    private val guard = parse("drawable/guard.xml")
    private val splash = parse("drawable/splash_icon.xml")
    private val animators = animators(splash)

    @Test
    fun givenLauncherForeground_whenDrawn_thenMatchesTheSplashIconsFirstFrameWithoutItsBackdrop() {
        val launcher = parse("drawable/ic_launcher_foreground.xml")
        assertEquals(draw(guard, skip = setOf("backdrop")), draw(launcher))
    }

    @Test
    fun givenLauncherBackground_whenDrawn_thenMatchesTheSplashIconsBackdrop() {
        val background = parse("drawable/ic_launcher_background.xml")
        val backdrop = guard.elements("group").single { it.androidName == "backdrop" }
        assertEquals(draw(background), drawGroup(backdrop))
    }

    @Test
    fun givenSplashIcon_whenTargetsResolved_thenEachNamesAPartOfTheGuardWithThatProperty() {
        assertEquals("@drawable/guard", splash.documentElement.android("drawable"))
        val nodes = (guard.elements("group") + guard.elements("path")).filter { it.androidName != null }.associateBy { it.androidName }
        for (animator in animators) {
            val node = checkNotNull(nodes[animator.target]) { "no ${animator.target} in guard.xml" }
            val properties = if (node.tagName == "group") GROUP_PROPERTIES else PATH_PROPERTIES
            assertTrue("${animator.target} has no ${animator.property}", animator.property in properties)
        }
    }

    @Test
    fun givenSplashIcon_whenTimed_thenEndsWithin600MsAndAtTheDurationTheAppWaitsFor() {
        val total = animators.maxOf { it.start + it.duration }
        assertTrue("total $total ms", total <= 600)
        val values = parse("values/themes.xml")
        val duration = values.elements("integer").single { it.getAttribute("name") == "splash_icon_duration" }.textContent.trim()
        assertEquals(total.toString(), duration)
        val themes = values.elements("item")
        assertEquals("@integer/splash_icon_duration", themes.single { it.getAttribute("name") == "windowSplashScreenAnimationDuration" }.textContent.trim())
        val icon = themes.single { it.getAttribute("name") == "windowSplashScreenAnimatedIcon" }.textContent.trim()
        assertEquals("@drawable/splash_icon", icon)
    }

    @Test
    fun givenSplashIcon_whenPlayed_thenRunsOnceAndEachAnimatorStartsFromTheValueBefore() {
        for ((key, chain) in animators.groupBy { it.target to it.property }) {
            var value = restValue(key.first, key.second)
            var end = 0
            for (animator in chain.sortedBy { it.start }) {
                assertNull("${animator.target}.${animator.property} repeats", animator.repeatCount)
                assertTrue("${animator.target}.${animator.property} overlaps", animator.start >= end)
                assertEquals("${animator.target}.${animator.property} at ${animator.start} ms", value, animator.from, EPSILON)
                value = animator.to
                end = animator.start + animator.duration
            }
        }
    }

    @Test
    fun givenSplashIcon_whenEnded_thenTheGuideStartsFromItsLastFrame() {
        val camera = guard.elements("group").single { it.androidName == "camera" }
        assertEquals(GuardFraming.PIVOT_X, camera.float("pivotX"), EPSILON)
        assertEquals(GuardFraming.PIVOT_Y, camera.float("pivotY"), EPSILON)
        assertEquals(SplashGuard.CAMERA_X, camera.float("pivotX") + camera.float("translateX"), EPSILON)
        assertEquals(SplashGuard.CAMERA_Y, camera.float("pivotY") + camera.float("translateY"), EPSILON)
        assertEquals(SplashGuard.CAMERA_SCALE, finalValue("camera", "scaleX"), EPSILON)
        assertEquals(SplashGuard.CAMERA_SCALE, finalValue("camera", "scaleY"), EPSILON)
        for (side in listOf("left", "right")) {
            assertEquals(SplashGuard.ARM, finalValue("${side}_arm", "rotation"), EPSILON)
            assertEquals(SplashGuard.FOREARM, finalValue("${side}_forearm", "rotation"), EPSILON)
        }
        assertEquals(SplashGuard.GLINT_ALPHA, finalValue("glint", "strokeAlpha"), EPSILON)
        assertEquals(0f, finalValue("crossed", "scaleX"), EPSILON)
        assertEquals(1f, finalValue("flex", "scaleX"), EPSILON)
        assertEquals(1f, finalValue("brace", "scaleX"), EPSILON)
        assertEquals(1f, finalValue("brace", "scaleY"), EPSILON)
    }

    private fun restValue(target: String, property: String): Float {
        val node = (guard.elements("group") + guard.elements("path")).single { it.androidName == target }
        val default = if (property.startsWith("scale") || property.endsWith("Alpha")) "1" else "0"
        return node.android(property)?.toFloat() ?: default.toFloat()
    }

    private fun finalValue(target: String, property: String): Float = animators.filter { it.target == target && it.property == property }.maxByOrNull { it.start }?.to ?: restValue(target, property)

    private class Animator(val target: String, val property: String, val from: Float, val to: Float, val start: Int, val duration: Int, val repeatCount: String?)

    private fun animators(avd: Document): List<Animator> = avd.elements("target").flatMap { target ->
        target.elements("objectAnimator").map {
            Animator(
                target = target.androidName!!,
                property = it.android("propertyName")!!,
                from = checkNotNull(it.android("valueFrom")) { "${target.androidName} has no valueFrom" }.toFloat(),
                to = it.android("valueTo")!!.toFloat(),
                start = it.android("startOffset")?.toInt() ?: 0,
                duration = it.android("duration")!!.toInt(),
                repeatCount = it.android("repeatCount"),
            )
        }
    }

    /** Every path as drawn: its attributes, its gradient, its clip paths and its transform, groups at scale 0 left out. */
    private fun draw(document: Document, skip: Set<String> = emptySet()): List<String> = drawGroup(document.documentElement, skip)

    private fun drawGroup(root: Element, skip: Set<String> = emptySet()): List<String> {
        val out = mutableListOf<String>()
        fun visit(group: Element, matrix: Affine, clips: List<String>) {
            var clipped = clips
            for (child in group.childElements()) {
                when (child.tagName) {
                    "clip-path" -> clipped = clipped + "${child.android("pathData")} ${matrix.key()}"

                    "path" -> out += "${child.drawnAttributes()} ${matrix.key()} clips=$clipped"

                    "group" -> if (child.androidName !in skip) {
                        val transform = child.transform()
                        if (transform != null) visit(child, matrix * transform, clipped)
                    }
                }
            }
        }
        visit(root, Affine.IDENTITY, emptyList())
        return out
    }

    private fun Element.drawnAttributes(): String {
        val attributes = attributes(this).filterKeys { it != "name" }.toSortedMap().toString()
        val gradients = elements("gradient").joinToString { attributes(it).toSortedMap().toString() }
        return "$attributes $gradients"
    }

    /** The group's transform as VectorDrawable applies it, or null when a zero scale hides it. */
    private fun Element.transform(): Affine? {
        val px = float("pivotX")
        val py = float("pivotY")
        val sx = android("scaleX")?.toFloat() ?: 1f
        val sy = android("scaleY")?.toFloat() ?: 1f
        if (sx == 0f || sy == 0f) return null
        val radians = Math.toRadians(float("rotation").toDouble())
        return Affine.translate(px + float("translateX"), py + float("translateY")) *
            Affine(cos(radians), sin(radians), -sin(radians), cos(radians), 0.0, 0.0) *
            Affine(sx.toDouble(), 0.0, 0.0, sy.toDouble(), 0.0, 0.0) *
            Affine.translate(-px, -py)
    }

    /** x' = a x + c y + e, y' = b x + d y + f. */
    private data class Affine(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) {
        operator fun times(o: Affine) = Affine(
            a * o.a + c * o.b,
            b * o.a + d * o.b,
            a * o.c + c * o.d,
            b * o.c + d * o.d,
            a * o.e + c * o.f + e,
            b * o.e + d * o.f + f,
        )

        fun key() = listOf(a, b, c, d, e, f).joinToString(",", "[", "]") { ((it * 10_000).roundToLong() / 10_000.0).toString() }

        companion object {
            val IDENTITY = Affine(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)

            fun translate(x: Float, y: Float) = Affine(1.0, 0.0, 0.0, 1.0, x.toDouble(), y.toDouble())
        }
    }

    private companion object {
        const val ANDROID = "http://schemas.android.com/apk/res/android"
        const val EPSILON = 1e-4f
        val GROUP_PROPERTIES = setOf("rotation", "pivotX", "pivotY", "scaleX", "scaleY", "translateX", "translateY")
        val PATH_PROPERTIES = setOf("pathData", "fillColor", "fillAlpha", "strokeColor", "strokeAlpha", "strokeWidth", "trimPathStart", "trimPathEnd", "trimPathOffset")

        fun parse(path: String): Document = DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(File("src/main/res/$path"))

        fun Document.elements(tag: String): List<Element> = documentElement.elements(tag)

        fun Element.elements(tag: String): List<Element> = getElementsByTagName(tag).let { list -> List(list.length) { list.item(it) as Element } }

        fun Element.childElements(): List<Element> = List(childNodes.length) { childNodes.item(it) }.filterIsInstance<Element>()

        fun Element.android(name: String): String? = getAttributeNodeNS(ANDROID, name)?.value

        fun Element.float(name: String): Float = android(name)?.toFloat() ?: 0f

        val Element.androidName: String? get() = android("name")

        fun attributes(element: Element): Map<String, String> = List(element.attributes.length) { element.attributes.item(it) }
            .filter { it.namespaceURI == ANDROID }
            .associate { it.localName to it.nodeValue }
    }
}
