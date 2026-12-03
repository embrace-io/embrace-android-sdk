package io.embrace.android.embracesdk.internal.api.delegate

import io.embrace.android.embracesdk.experiments.TrackedEntry
import io.embrace.android.embracesdk.experiments.TrackedExperiment
import io.embrace.android.embracesdk.experiments.TrackedFeatureFlag
import io.embrace.android.embracesdk.internal.api.ExperimentApi
import io.embrace.android.embracesdk.internal.capture.experiment.ExperimentApiCall
import io.embrace.android.embracesdk.internal.capture.experiment.ExperimentKind
import io.embrace.android.embracesdk.internal.capture.experiment.ExperimentTrackingService
import io.embrace.android.embracesdk.internal.capture.experiment.TrackedData
import io.embrace.android.embracesdk.internal.clock.Clock

internal class ExperimentApiDelegate(
    private val clock: Clock,
    private val experimentTrackingService: Lazy<ExperimentTrackingService>,
) : ExperimentApi {

    override fun createExperiment(id: String, variant: String?, startedAtMs: Long?): TrackedExperiment =
        TrackedExperimentImpl(id, variant, startedAtMs)

    override fun trackExperiments(experiments: List<TrackedExperiment>) {
        experimentTrackingService.value.track(experiments.toData(ExperimentKind.Experiment))
    }

    override fun untrackExperiments(ids: List<String>, endedAtMs: Long?) {
        experimentTrackingService.value.untrack(ExperimentKind.Experiment, ids, endedAtMs ?: now())
    }

    override fun createFeatureFlag(id: String, variant: String?, startedAtMs: Long?): TrackedFeatureFlag =
        TrackedFeatureFlagImpl(id, variant, startedAtMs)

    override fun trackFeatureFlags(flags: List<TrackedFeatureFlag>) {
        experimentTrackingService.value.track(flags.toData(ExperimentKind.FeatureFlag))
    }

    override fun untrackFeatureFlags(ids: List<String>, endedAtMs: Long?) {
        experimentTrackingService.value.untrack(ExperimentKind.FeatureFlag, ids, endedAtMs ?: now())
    }

    /**
     * Commits calls that were made before the SDK started in one go in the service.
     */
    fun replay(calls: List<ExperimentApiCall>) {
        if (calls.isNotEmpty()) {
            experimentTrackingService.value.bulkModify(calls)
        }
    }

    private fun now(): Long = clock.now()

    private fun List<TrackedEntry>.toData(kind: ExperimentKind): List<TrackedData> =
        map { entry ->
            TrackedData(
                kind = kind,
                id = entry.id,
                startTimeMs = entry.startedAtMs ?: now(),
                variant = entry.variant,
            )
        }
}
