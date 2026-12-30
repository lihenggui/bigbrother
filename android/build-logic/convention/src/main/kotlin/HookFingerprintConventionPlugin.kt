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

import com.android.build.api.dsl.LibraryExtension
import com.android.build.api.variant.BuildConfigField
import com.android.build.api.variant.LibraryAndroidComponentsExtension
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register
import java.io.File
import java.security.MessageDigest

/**
 * Adds `BuildConfig.FINGERPRINT` to the hook module, a hash of the code that runs in the hooked processes.
 *
 * Those processes keep the hook they loaded until the app replaces it or the device restarts. By comparing
 * fingerprints, the app does either only after an update that changed the hook.
 */
class HookFingerprintConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.withPlugin("com.android.library") {
                extensions.configure<LibraryExtension> { buildFeatures.buildConfig = true }
                extensions.configure<LibraryAndroidComponentsExtension> {
                    onVariants { variant ->
                        val fingerprint = tasks.register<FingerprintHook>("${variant.name}HookFingerprint") {
                            // The texts in src/main/res are read from the installed APK, so they are always current.
                            sources.from("src/main/kotlin", "src/main/resources", "consumer-rules.pro", rootDir.resolve("core/model/src/main/kotlin"))
                            libraries.set(
                                variant.runtimeConfiguration.incoming.artifacts.resolvedArtifacts.map { artifacts ->
                                    artifacts.map { it.id.componentIdentifier }
                                        .filterIsInstance<ModuleComponentIdentifier>()
                                        .map { it.displayName }
                                },
                            )
                            output.set(layout.buildDirectory.file("hook-fingerprint/${variant.name}.txt"))
                        }
                        variant.buildConfigFields?.put(
                            "FINGERPRINT",
                            fingerprint.flatMap { it.output }.map { BuildConfigField("String", "\"${it.asFile.readText()}\"", null) },
                        )
                    }
                }
            }
        }
    }
}

/** Hashes the sources by relative path and content, and the resolved versions of the bundled libraries. */
@CacheableTask
abstract class FingerprintHook : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val libraries: SetProperty<String>

    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun fingerprint() {
        val files = sortedMapOf<String, File>()
        sources.asFileTree.visit { if (!isDirectory) files[relativePath.pathString] = file }
        val digest = MessageDigest.getInstance("SHA-256")
        for ((path, file) in files) {
            digest.update("$path:${file.length()}\n".toByteArray())
            digest.update(file.readBytes())
        }
        libraries.get().sorted().forEach { digest.update("$it\n".toByteArray()) }
        output.get().asFile.writeText(digest.digest().joinToString("") { "%02x".format(it) })
    }
}
