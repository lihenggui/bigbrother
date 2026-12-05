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

package li.mercury.bigbrother

import com.android.build.api.dsl.CommonExtension
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.withType

/** SDK levels and language level shared by every Android module. */
internal fun Project.configureKotlinAndroid(commonExtension: CommonExtension) {
    commonExtension.apply {
        // Compose 1.13 requires compiling against the 37.1 platform or later.
        compileSdk {
            version = release(37) { minorApiLevel = 2 }
        }
        defaultConfig.apply {
            // The module requires a GKI 2.0 kernel, which ships with Android 12.
            minSdk = 31
        }
        compileOptions.apply {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
        // Unit tests run on the JVM: Android calls such as SystemClock and
        // Log return defaults there instead of failing.
        testOptions.unitTests.isReturnDefaultValues = true
    }
    configureScreenshotTests()
}

private fun Project.configureScreenshotTests() {
    val includeScreenshotTests = providers.gradleProperty("includeScreenshotTests").orNull == "true"
    val projectPath = path
    val requestedPlainTest = gradle.startParameter.taskNames.any { name ->
        val task = name.substringAfterLast(':')
        !task.contains("Roborazzi", ignoreCase = true) &&
            task.startsWith("test", ignoreCase = true) &&
            (!name.contains(':') || name.substringBeforeLast(':') == projectPath)
    }
    val testTasks = tasks.withType<Test>()
    // Inspect the resolved task graph so abbreviated task names (such as :app:vRD)
    // and mixed unit+screenshot invocations apply the right filter per module.
    gradle.taskGraph.whenReady {
        val hasRoborazziInProject = allTasks.any { task ->
            task.project.path == projectPath &&
                (
                    task.name.startsWith("verifyRoborazzi") ||
                        task.name.startsWith("recordRoborazzi") ||
                        task.name.startsWith("compareRoborazzi")
                    )
        }
        testTasks.configureEach {
            if (hasRoborazziInProject && !requestedPlainTest && !includeScreenshotTests) {
                include("**/*ScreenshotTests.class", "**/*ScreenshotTests$*.class")
                filter { isFailOnNoMatchingTests = false }
            } else if (!hasRoborazziInProject && !includeScreenshotTests) {
                exclude("**/*ScreenshotTests.class", "**/*ScreenshotTests$*.class")
            }
        }
    }
}
