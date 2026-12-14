package no.novari.flyt.gateway.instance.exception

import no.novari.flyt.gateway.instance.model.MultipartFileUpload
import org.springframework.http.HttpStatus

class MultipartFileUploadException(
    val file: MultipartFileUpload,
    postResponse: String,
    cause: Throwable? = null,
    /** The status the gateway answers with. Only [HttpStatus.BAD_GATEWAY] is retried. */
    val gatewayStatus: HttpStatus = HttpStatus.BAD_GATEWAY,
) : RuntimeException("Could not post file=$file. POST response='$postResponse'", cause)
