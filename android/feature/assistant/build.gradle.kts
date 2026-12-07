plugins {
    id("wellness.android.feature")
}

dependencies {
    // Sub-views (NEW_THREAD, THREAD, HISTORY) live in AssistantStore so active
    // polls survive navigation; system Back walks sub-views via BackHandler.
    implementation(libs.androidx.activity.compose)
}
