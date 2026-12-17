package io.embrace.android.embracesdk.internal.capture.session

import io.embrace.android.embracesdk.internal.arch.attrs.toEmbraceAttributeName
import io.embrace.android.embracesdk.internal.arch.datasource.TelemetryDestination
import io.embrace.android.embracesdk.internal.config.ConfigService
import io.embrace.android.embracesdk.internal.store.PersistedSdkStateStore
import io.embrace.android.embracesdk.internal.telemetry.AppliedLimitType
import io.embrace.android.embracesdk.internal.telemetry.InternalTelemetryService

internal class EmbraceUserSessionProperties(
    private val stateStore: PersistedSdkStateStore,
    configService: ConfigService,
    private val destination: TelemetryDestination,
    private val telemetryService: InternalTelemetryService,
) {
    private data class PropertyEntry(val value: String, val scope: PropertyScope)

    private val propertyLimit = configService.sessionBehavior.getMaxUserSessionProperties()

    private val lock = Any()

    private val properties: MutableMap<String, PropertyEntry> by lazy {
        stateStore.snapshot().sessionProperties.mapValues {
            PropertyEntry(it.value, PropertyScope.Permanent)
        }.toMutableMap()
    }

    // batched rather than written soon: a soon write is shared only while one is still queued, so permanent properties set
    // a few milliseconds apart would each cost a write, where the batch writes once for all set within its delay
    private fun persistPermanentProperties() {
        stateStore.update {
            sessionProperties = properties.entries
                .filter { it.value.scope == PropertyScope.Permanent }
                .associate { it.key to it.value.value }
        }
    }

    /**
     * Adds a user session property, returning true if it was successfully added.
     */
    fun add(sanitizedKey: String, sanitizedValue: String, scope: PropertyScope): Boolean {
        synchronized(lock) {
            val totalCount = properties.size
            if (totalCount > propertyLimit || totalCount == propertyLimit && !properties.containsKey(sanitizedKey)) {
                telemetryService.trackAppliedLimit("session_property", AppliedLimitType.Drop)
                return false
            }
            val previous = properties[sanitizedKey]
            val entry = PropertyEntry(sanitizedValue, scope)
            properties[sanitizedKey] = entry
            // re-adding a stored permanent property unchanged, as apps do on every launch, writes nothing
            if (entry != previous && (scope == PropertyScope.Permanent || previous?.scope == PropertyScope.Permanent)) {
                persistPermanentProperties()
            }
            destination.addSessionPartAttribute(
                sanitizedKey.toEmbraceAttributeName(),
                sanitizedValue,
            )
            return true
        }
    }

    /**
     * Removes a user session property, returning true if it was removed.
     */
    fun remove(sanitizedKey: String): Boolean {
        synchronized(lock) {
            val entry = properties.remove(sanitizedKey) ?: return false
            if (entry.scope == PropertyScope.Permanent) {
                persistPermanentProperties()
            }
            destination.removeSessionPartAttribute(sanitizedKey.toEmbraceAttributeName())
            return true
        }
    }

    /**
     * Gets a Map representation of all current user session properties.
     */
    fun get(): Map<String, String> = synchronized(lock) {
        properties.mapValues { it.value.value }
    }

    /**
     * Notify that the user session has ended so that its user session properties can be cleared.
     */
    fun onUserSessionEnded() {
        synchronized(lock) {
            val iter = properties.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.scope == PropertyScope.UserSession) {
                    iter.remove()
                }
            }
        }
    }

    /**
     * Adds all user session properties to the session part span.
     */
    fun addPropsForNewSessionPartSpan() {
        synchronized(lock) {
            properties.forEach { (key, entry) ->
                destination.addSessionPartAttribute(key.toEmbraceAttributeName(), entry.value)
            }
        }
    }
}
