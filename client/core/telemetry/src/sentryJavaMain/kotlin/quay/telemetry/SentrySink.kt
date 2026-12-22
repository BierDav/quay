package quay.telemetry

import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.metrics.SentryMetricsParameters
import io.sentry.protocol.Message
import io.sentry.protocol.User

/** Reports through Sentry's Java SDK, once the platform has started it. */
internal class SentrySink(private val onClose: () -> Unit = {}) : TelemetrySink {
    override fun distribution(name: String, value: Double, unit: String, attributes: Map<String, Any>) =
        Sentry.metrics().distribution(name, value, unit, SentryMetricsParameters.create(attributes))

    override fun problem(kind: String, title: String, attributes: Map<String, Any>) {
        val event = SentryEvent().apply {
            level = SentryLevel.WARNING
            message = Message().apply { message = title }
            fingerprints = listOf(kind)
            attributes.forEach { (key, value) -> setTag(key, value.toString()) }
        }
        Sentry.captureEvent(event)
    }

    override fun user(account: TelemetryAccount?) = Sentry.setUser(
        account?.let {
            User().apply {
                id = it.profileId
                username = it.name
            }
        },
    )

    override fun close() {
        onClose()
        // Runs on the UI thread, which must not wait for a Sentry that doesn't answer.
        Sentry.getCurrentScopes().options.apply {
            flushTimeoutMillis = 0
            shutdownTimeoutMillis = 0
        }
        Sentry.close()
    }
}

/** What Android and the Mac app have in common; [version] is the app's own. */
internal fun SentryOptions.useQuay(config: TelemetryConfig, version: String) {
    dsn = config.dsn
    environment = config.environment
    release = "quay@$version"
    isSendDefaultPii = false
    // The computer's name says nothing about a bug.
    isAttachServerName = false
    addInAppInclude("quay")
    addInAppInclude("io.github.bierdav.quay")
    beforeSend = SentryOptions.BeforeSendCallback { event, _ ->
        event.message?.apply {
            message = message?.let(::redacted)
            formatted = formatted?.let(::redacted)
        }
        event.exceptions?.forEach { it.value = it.value?.let(::redacted) }
        event
    }
    beforeBreadcrumb = SentryOptions.BeforeBreadcrumbCallback { breadcrumb, _ ->
        breadcrumb.message = breadcrumb.message?.let(::redacted)
        breadcrumb.data.forEach { (key, value) -> if (value is String) breadcrumb.setData(key, redacted(value)) }
        breadcrumb
    }
}
