package no.novari.flyt.gateway.instance.error

import jakarta.servlet.http.HttpServletRequest
import jakarta.validation.UnexpectedTypeException
import jakarta.validation.ValidationException
import org.apache.tomcat.util.http.fileupload.FileUploadException
import org.apache.tomcat.util.http.fileupload.InvalidFileNameException
import org.apache.tomcat.util.http.fileupload.MultipartStream
import org.slf4j.LoggerFactory
import org.springframework.context.MessageSourceResolvable
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.ProblemDetail
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.AuthenticationException
import org.springframework.web.ErrorResponseException
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.ServletWebRequest
import org.springframework.web.context.request.WebRequest
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.multipart.MultipartException
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler
import tools.jackson.databind.exc.InvalidNullException
import tools.jackson.databind.exc.MismatchedInputException
import java.io.IOException
import java.time.OffsetDateTime
import org.springframework.web.ErrorResponse as SpringErrorResponse

/**
 * Spring MVC's own exceptions get their status from the base class, such as 404, 405 with `Allow`, 413 and 415.
 * Every response gets the gateways' documented [ErrorResponse] body.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
class GlobalExceptionHandler : ResponseEntityExceptionHandler() {
    private val log = LoggerFactory.getLogger(GlobalExceptionHandler::class.java)

    override fun handleExceptionInternal(
        ex: Exception,
        body: Any?,
        headers: HttpHeaders,
        statusCode: HttpStatusCode,
        request: WebRequest,
    ): ResponseEntity<Any>? {
        val servletRequest = (request as? ServletWebRequest) ?: return null
        if (servletRequest.response?.isCommitted == true) {
            return null
        }
        // The base class answers some failures in the gateway itself with 500, such as an unwritable response,
        // without logging them. A ResponseStatusException is thrown on purpose and logged where it is thrown.
        if (statusCode.is5xxServerError && ex !is ErrorResponseException) {
            log.error("Unexpected error while handling request: {}", servletRequest.request.requestURI, ex)
        }
        val message =
            when (ex) {
                is MethodArgumentNotValidException -> {
                    ex.bindingResult.allErrors.constraintMessages()
                }

                is HandlerMethodValidationException -> {
                    ex.allErrors.constraintMessages()
                }

                is HttpMessageNotReadableException -> {
                    discardRequestBody(servletRequest.request)
                    buildNotReadableMessage(ex)
                }

                else -> {
                    (body as? ProblemDetail)?.detail ?: (ex as? SpringErrorResponse)?.body?.detail
                }
            }
        return buildError(statusCode, message, servletRequest.request.requestURI, headers)
    }

    @ExceptionHandler(ValidationException::class)
    fun handleValidationException(
        ex: ValidationException,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        // A constraint on a type it cannot validate is a mistake in the gateway, not in the request.
        if (ex is UnexpectedTypeException) {
            return handleGeneric(ex, request)
        }
        return buildError(HttpStatus.BAD_REQUEST, "Ugyldig forespørsel. Se feltfeil for detaljer.", request.requestURI)
    }

    // Its subclass MaxUploadSizeExceededException gets 413 from the base class.
    @ExceptionHandler(MultipartException::class)
    fun handleMultipart(
        ex: MultipartException,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        if (!ex.isMalformedRequest()) {
            return handleGeneric(ex, request)
        }
        log.warn("Malformed multipart request: {}", request.requestURI, ex)
        return buildError(HttpStatus.BAD_REQUEST, "Ugyldig multipart-forespørsel.", request.requestURI)
    }

    // Let Spring Security's ExceptionTranslationFilter answer, e.g. 403 when @PreAuthorize denies access.
    @ExceptionHandler(AccessDeniedException::class, AuthenticationException::class)
    fun rethrowSecurityException(ex: RuntimeException): Nothing = throw ex

    @ExceptionHandler(Exception::class)
    fun handleGeneric(
        ex: Exception,
        request: HttpServletRequest,
    ): ResponseEntity<Any> {
        log.error("Unexpected error while handling request: {}", request.requestURI, ex)
        return buildError(
            HttpStatus.INTERNAL_SERVER_ERROR,
            "En uventet feil oppsto. Prøv igjen senere.",
            request.requestURI,
        )
    }

    private fun buildError(
        status: HttpStatusCode,
        message: String?,
        path: String,
        headers: HttpHeaders = HttpHeaders.EMPTY,
    ): ResponseEntity<Any> =
        ResponseEntity
            .status(status)
            .headers(headers)
            .body(
                ErrorResponse(
                    timestamp = OffsetDateTime.now(),
                    status = status.value(),
                    // A status outside HttpStatus, such as 499 from a ResponseStatusException, has no reason phrase.
                    error = HttpStatus.resolve(status.value())?.reasonPhrase ?: "Http Status ${status.value()}",
                    message = message,
                    path = path,
                ),
            )

    private fun List<MessageSourceResolvable>.constraintMessages(): String =
        joinToString("; ") { it.defaultMessage ?: "Ugyldig forespørsel. Se feltfeil for detaljer." }

    private fun buildNotReadableMessage(ex: HttpMessageNotReadableException): String {
        val cause = ex.mostSpecificCause
        if (cause is InvalidNullException) {
            val fieldName = cause.path.lastOrNull()?.propertyName
            if (!fieldName.isNullOrBlank()) {
                return "Mangler påkrevd felt: $fieldName"
            }
        }
        if (cause is MismatchedInputException) {
            val fieldName = cause.path.lastOrNull()?.propertyName
            if (!fieldName.isNullOrBlank()) {
                return "Ugyldig verdi for felt: $fieldName"
            }
        }
        return "Ugyldig forespørsel. Mangler påkrevde felter eller ugyldig JSON."
    }

    private fun discardRequestBody(request: HttpServletRequest) {
        try {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val input = request.inputStream
            while (input.read(buffer) != -1) {
            }
        } catch (_: Exception) {
        }
    }

    /**
     * True when the request body or its part headers are malformed. The parsers wrap their verdicts in other
     * exceptions, and wrap I/O failures in their own, so the whole cause chain is checked: a plain I/O failure
     * (storing the parts, the upload folder) or an unknown failure stays 500.
     */
    private fun MultipartException.isMalformedRequest(): Boolean {
        val seen = mutableSetOf<Throwable>()
        val chain = generateSequence<Throwable>(this) { it.cause }.takeWhile(seen::add).toList()
        val ioFailure = chain.any { it is IOException && !it.isParserVerdict() }
        val clientError =
            cause == null ||
                chain.any { it.isParserVerdict() || it is InvalidFileNameException || it is IllegalArgumentException }
        return clientError && !ioFailure
    }

    private fun Throwable.isParserVerdict(): Boolean =
        this is FileUploadException ||
            this is MultipartStream.MalformedStreamException ||
            this is MultipartStream.IllegalBoundaryException
}
