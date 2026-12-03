package io.embrace.android.embracesdk.internal.api

import io.embrace.android.embracesdk.annotation.InternalApi
import io.embrace.android.embracesdk.experiments.TrackedExperiment
import io.embrace.android.embracesdk.experiments.TrackedFeatureFlag

/**
 * The public API used to track experiment and feature-flag state on a given device for the current app instance. IDs are unique within
 * each kind, so an experiment and a feature flag may share an ID. The SDK does not persist this state, and users need to call this each
 * time the app starts up.
 */
@OptIn(ExperimentalSubclassOptIn::class)
@SubclassOptInRequired(InternalApi::class)
public interface ExperimentApi {

    /**
     * Creates a [TrackedExperiment] with an optional [variant] and a timestamp [startedAtMs] in milliseconds from epoch observed from
     * the client-side that denotes when the experiment variant was first applied.
     */
    public fun createExperiment(id: String, variant: String? = null, startedAtMs: Long? = null): TrackedExperiment

    /**
     * Tracks a single experiment membership that this app instance has been bucketed into. A null [startedAtMs] means the time at which
     * this call is made will be used.
     */
    public fun trackExperiment(id: String, variant: String? = null, startedAtMs: Long? = null): Unit =
        trackExperiments(listOf(createExperiment(id, variant, startedAtMs)))

    /**
     * Tracks the given experiment memberships that this app instance has been bucketed into.
     */
    public fun trackExperiments(experiments: List<TrackedExperiment>)

    /**
     * Stops tracking a single experiment on this app instance. A null [endedAtMs] means the time at which this call is made will be used.
     */
    public fun untrackExperiment(id: String, endedAtMs: Long? = null): Unit =
        untrackExperiments(listOf(id), endedAtMs)

    /**
     * Stops tracking the given experiments on this app instance at the given time. An experiment can only be untracked after it has
     * first been tracked. Untracking an experiment that has not been tracked has no affect. A null [endedAtMs] means the time at which
     * this call is made will be used.
     */
    public fun untrackExperiments(ids: List<String>, endedAtMs: Long? = null)

    /**
     * Creates a [TrackedFeatureFlag] with an optional [variant] and a timestamp [startedAtMs] in milliseconds from epoch observed from
     * the client-side that denotes when the flag was first applied.
     */
    public fun createFeatureFlag(id: String, variant: String? = null, startedAtMs: Long? = null): TrackedFeatureFlag

    /**
     * Tracks a single enabled feature flag that applies to this app instance, optionally with the [variant] of the flag that was
     * applied. A null [startedAtMs] means the time at which this call is made will be used.
     */
    public fun trackFeatureFlag(id: String, variant: String? = null, startedAtMs: Long? = null): Unit =
        trackFeatureFlags(listOf(createFeatureFlag(id, variant, startedAtMs)))

    /**
     * Tracks the given enabled feature flags that apply to this app instance.
     */
    public fun trackFeatureFlags(flags: List<TrackedFeatureFlag>)

    /**
     * Stops tracking a single feature flag enablement on this app instance. A null [endedAtMs] means the time at which this call is made
     * will be used.
     */
    public fun untrackFeatureFlag(id: String, endedAtMs: Long? = null): Unit =
        untrackFeatureFlags(listOf(id), endedAtMs)

    /**
     * Stops tracking the given feature flag enablements on this app instance at the given time. A feature flag can only be untracked
     * after it has first been tracked. Untracking a feature flag that has not been previously enabled has no affect. A null [endedAtMs]
     * means the time at which this call is made will be used.
     */
    public fun untrackFeatureFlags(ids: List<String>, endedAtMs: Long? = null)
}
