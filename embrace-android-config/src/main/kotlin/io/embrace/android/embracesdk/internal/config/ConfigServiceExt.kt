package io.embrace.android.embracesdk.internal.config

/**
 * Whether state changes go to a journal kept per session part rather than to one span per state.
 *
 * Its own rollout only counts where what it is built on is in use: state capture itself, session parts persisted
 * as multiple files, since the journal needs a part's directory, and the Kotlin implementation of OpenTelemetry.
 */
fun ConfigService.isStateJournalEnabled(): Boolean =
    config.appState.journalRolloutEnabled &&
        config.autoDataCapture.stateCaptureEnabled &&
        config.persistence.multiFileEnabled &&
        otelBehavior.shouldUseKotlinSdk()
