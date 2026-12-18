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

import java.util.Properties

plugins {
    alias(libs.plugins.bigbrother.android.application)
    alias(libs.plugins.bigbrother.android.application.compose)
    alias(libs.plugins.bigbrother.android.hilt)
    alias(libs.plugins.bigbrother.flashable.module)
    alias(libs.plugins.baselineprofile)
    alias(libs.plugins.dependencyGuard)
    alias(libs.plugins.roborazzi)
}

// Release signing is configured in keystore.properties (not in version
// control), with the keys storeFile, storePassword, keyAlias and keyPassword.
val keystoreProperties = rootProject.file("keystore.properties")
    .takeIf { it.isFile }
    ?.let { file -> Properties().apply { file.inputStream().use(::load) } }

// Without a release key the release build stays unsigned so F-Droid can build
// app-release-unsigned.apk directly; scripts/build.sh passes -PdebugSignRelease
// for local and CI test builds.
val debugSignRelease = providers.gradleProperty("debugSignRelease").isPresent

android {
    namespace = "li.mercury.bigbrother"

    // Omit the Google Play encrypted dependency block for F-Droid and reproducible builds.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    signingConfigs {
        if (keystoreProperties != null) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "li.mercury.bigbrother"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        debug {
            isPseudoLocalesEnabled = true
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // Omit META-INF/version-control-info.textproto so builds do not vary with VCS state.
            vcsInfo.include = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.findByName("release")
                ?: if (debugSignRelease) signingConfigs.getByName("debug") else null
        }
        // Keep the release key out of the plugin's profiling builds.
        create("benchmarkRelease") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
        }
        create("nonMinifiedRelease") {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    androidResources {
        // Locales the app is translated into; drives the per-app language picker.
        generateLocaleConfig = true
        localeFilters += providers.gradleProperty("appLocales").get().split(',')
    }

    packaging.resources {
        // Keep one copy of the identical Apache license and the separate protobuf license.
        excludes += listOf(
            "META-INF/androidx/collection/collection-ktx/LICENSE.txt",
            "META-INF/androidx/collection/collection/LICENSE.txt",
            "META-INF/androidx/datastore/datastore-core-okio/LICENSE.txt",
            "META-INF/androidx/datastore/datastore-preferences-proto/LICENSE.txt",
            "META-INF/androidx/lifecycle/lifecycle-common-java8/LICENSE.txt",
            "META-INF/androidx/lifecycle/lifecycle-common/LICENSE.txt",
            "META-INF/*.version",
        )
    }

    testOptions.unitTests.isIncludeAndroidResources = true
}

androidComponents {
    // The locale filter would otherwise drop the pseudo-locales from debug builds.
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.androidResources.localeFilters.addAll("en-rXA", "ar-rXB")
    }
}

dependencies {
    implementation(projects.feature.applist.api)
    implementation(projects.feature.applist.impl)
    implementation(projects.feature.appdetail.api)
    implementation(projects.feature.appdetail.impl)
    implementation(projects.feature.jail.api)
    implementation(projects.feature.jail.impl)
    implementation(projects.feature.overview.api)
    implementation(projects.feature.overview.impl)
    implementation(projects.feature.timeline.api)
    implementation(projects.feature.timeline.impl)
    implementation(projects.feature.search.impl)
    implementation(projects.feature.settings.api)
    implementation(projects.feature.settings.impl)

    implementation(projects.core.data)
    implementation(projects.core.designsystem)
    implementation(projects.core.navigation)
    implementation(projects.core.ui)

    implementation(projects.hook)

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.androidx.compose.material3.adaptive.navigation3)
    implementation(libs.androidx.compose.material3.adaptive.navigationSuite)
    implementation(libs.androidx.lifecycle.runtimeCompose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.coil)
    implementation(libs.androidx.lifecycle.viewModel.navigation3)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.navigationEvent)
    implementation(libs.androidx.compose.material3)

    testImplementation(libs.robolectric)
    testImplementation(projects.core.screenshotTesting)
    testImplementation(projects.core.testing)

    baselineProfile(projects.benchmarks)
}

baselineProfile {
    automaticGenerationDuringBuild = false
    mergeIntoMain = false
    saveInSrc = true
    dexLayoutOptimization = true
}

// Every library in the release APK, checked in (app/dependencies/): a new
// one, direct or transitive, comes in with a reviewed change.
dependencyGuard {
    configuration("releaseRuntimeClasspath")
}
