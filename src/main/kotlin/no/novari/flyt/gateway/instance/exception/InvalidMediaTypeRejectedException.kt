package no.novari.flyt.gateway.instance.exception

import org.springframework.http.InvalidMediaTypeException

/** The instance gave a media type that cannot be parsed, such as `pdf`. Rejected with 422, not a system error. */
internal class InvalidMediaTypeRejectedException(
    cause: InvalidMediaTypeException,
) : AbstractInstanceRejectedException("Invalid media type '${cause.mediaType}'") {
    init {
        initCause(cause)
    }
}

/** Runs the gateway's mapper. The media types it parses come from the instance, so an invalid one rejects it. */
internal inline fun <T> rejectingInvalidMediaType(map: () -> T): T =
    try {
        map()
    } catch (e: InvalidMediaTypeException) {
        throw InvalidMediaTypeRejectedException(e)
    }
