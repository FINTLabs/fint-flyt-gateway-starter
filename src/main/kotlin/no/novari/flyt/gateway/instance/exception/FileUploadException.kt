package no.novari.flyt.gateway.instance.exception

import no.novari.flyt.gateway.instance.model.File
import org.springframework.http.HttpStatus

class FileUploadException(
    val file: File,
    postResponse: String,
    cause: Throwable? = null,
    /** The status the gateway answers with. Only [HttpStatus.BAD_GATEWAY] is retried. */
    val gatewayStatus: HttpStatus = HttpStatus.BAD_GATEWAY,
) : RuntimeException("Could not post file=$file. POST response='$postResponse'", cause)
