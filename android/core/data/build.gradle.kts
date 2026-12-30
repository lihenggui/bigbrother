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

plugins {
    alias(libs.plugins.bigbrother.android.library)
    alias(libs.plugins.bigbrother.android.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "li.mercury.bigbrother.core.data"
}

dependencies {
    api(projects.core.common)
    api(projects.core.model)

    implementation(projects.core.datastore)

    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.libsu.core)
    implementation(libs.libxposed.service)

    testImplementation(projects.core.testing)
    testImplementation(libs.kotlin.test.junit)
    // The binder interface behind the service, which has no public way to connect a test to it.
    testImplementation(libs.libxposed.interfaces)
    testImplementation(libs.kotlinx.coroutines.test)
    // For repository tests that exercise Android framework APIs (PackageManager, Context, File).
    testImplementation(libs.robolectric)
}

val bbdCliErrors = rootDir.resolve("../testdata/protocol/bbd-cli-errors.txt")
val bbdResponses = rootDir.resolve("../testdata/protocol/bbd")
tasks.withType<Test>().configureEach {
    inputs.dir(bbdResponses).withPropertyName("bbdResponses").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(bbdCliErrors).withPropertyName("bbdCliErrors").withPathSensitivity(PathSensitivity.RELATIVE)
}
