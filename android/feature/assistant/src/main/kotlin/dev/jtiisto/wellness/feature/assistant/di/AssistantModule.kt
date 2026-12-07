package dev.jtiisto.wellness.feature.assistant.di

import dev.jtiisto.wellness.feature.assistant.AssistantViewModel
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import java.time.ZoneId

/**
 * Koin bindings for `:feature:assistant`.
 *
 * `AssistantStore` and `AssistantEvents` are app-lived singletons in `:core:data`
 * so active turns and snackbar notices outlive tab switches.
 */
val assistantModule = module {
    viewModel {
        AssistantViewModel(
            store = get(),
            zone = ZoneId.systemDefault(),
        )
    }
}
