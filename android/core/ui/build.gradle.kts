plugins {
    id("wellness.android.library")
    alias(libs.plugins.kotlin.compose)
}

android {
    buildFeatures {
        compose = true
    }
    sourceSets {
        // Stage repo-wide golden fixtures so MarkdownParserTest pins the exact
        // report-completed.json payload bytes alongside unit vectors.
        getByName("test") {
            resources.directories.add(layout.settingsDirectory.dir("testdata").asFile.path)
        }
    }
}

dependencies {
    // `api`, not `implementation`: shared composables take :core:data types
    // (SyncStatus today) in their signatures, so callers need them resolvable.
    api(project(":core:data"))

    api(platform(libs.compose.bom))
    api(libs.compose.ui)
    api(libs.compose.ui.graphics)
    api(libs.compose.material3)
    api(libs.compose.material.icons.extended)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    // Parser only — no HTML renderer is used anywhere in the client.
    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.gfm.tables)
}
