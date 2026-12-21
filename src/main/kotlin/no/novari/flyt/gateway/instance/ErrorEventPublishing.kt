package no.novari.flyt.gateway.instance

import org.slf4j.Logger

/**
 * Publishes an error event, and logs a failure instead of throwing it: the client gets the status the processor
 * chose, such as 422, even when Kafka cannot take the event.
 */
internal inline fun publishErrorEvent(
    log: Logger,
    publish: () -> Unit,
) {
    try {
        publish()
    } catch (publishException: Exception) {
        log.error("Could not publish error event", publishException)
    }
}
