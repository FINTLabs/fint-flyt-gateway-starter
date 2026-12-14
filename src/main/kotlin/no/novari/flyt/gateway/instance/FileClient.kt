package no.novari.flyt.gateway.instance

import no.novari.flyt.gateway.instance.exception.FileUploadException
import no.novari.flyt.gateway.instance.exception.MultipartFileUploadException
import no.novari.flyt.gateway.instance.model.File
import no.novari.flyt.gateway.instance.model.MultipartFileUpload
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.core.io.InputStreamResource
import org.springframework.core.retry.RetryException
import org.springframework.core.retry.RetryPolicy
import org.springframework.core.retry.RetryTemplate
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.MultiValueMap
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.body
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID

class FileClient(
    @param:Qualifier("fileRestClient")
    private val restClient: RestClient,
    @param:Value("\${novari.flyt.file-service-url}")
    private val fileServiceUrl: String,
) {
    fun postFile(file: File): UUID = withRetry({ recover(it, file) }) { attempt -> upload(file, attempt) }

    fun postFile(file: MultipartFileUpload): UUID =
        withRetry({ recover(it, file) }) { attempt -> upload(file, attempt) }

    private fun upload(
        file: File,
        attempt: Int,
    ): UUID {
        val uri = fileServiceUri()

        try {
            log.debug(
                "Posting file to file service, attempt={}, uri={}, file={}",
                attempt,
                uri,
                file.toDebugLogString(),
            )

            val response =
                restClient
                    .post()
                    .uri(URI.create(uri))
                    .body(file)
                    .retrieve()
                    .body(UUID::class.java)

            if (response == null) {
                log.debug(
                    "File upload returned empty response body, attempt={}, uri={}, file={}",
                    attempt,
                    uri,
                    file.toDebugLogString(),
                )
                throw FileUploadException(file, "Empty response body")
            }

            log.debug(
                "File upload succeeded, attempt={}, uri={}, fileId={}, file={}",
                attempt,
                uri,
                response,
                file.toDebugLogString(),
            )
            return response
        } catch (ex: RestClientResponseException) {
            val status = ex.statusCode.value()
            val statusText = ex.statusText.ifBlank { "Unknown status" }
            log.debug(
                "File upload failed with HTTP response, attempt={}, uri={}, status={}, statusText={}, file={}",
                attempt,
                uri,
                status,
                statusText,
                file.toDebugLogString(),
            )
            throw FileUploadException(file, "HTTP $status $statusText", gatewayStatus = ex.gatewayStatus())
        } catch (ex: RestClientException) {
            log.debug(
                "File upload failed before receiving HTTP response, attempt={}, uri={}, exceptionType={}, message={}, file={}",
                attempt,
                uri,
                ex::class.qualifiedName,
                ex.message,
                file.toDebugLogString(),
                ex,
            )
            throw ex
        }
    }

    private fun upload(
        file: MultipartFileUpload,
        attempt: Int,
    ): UUID {
        val uri = fileServiceUri()

        try {
            log.debug(
                "Posting multipart file to file service, attempt={}, uri={}, file={}",
                attempt,
                uri,
                file.toDebugLogString(),
            )

            val response =
                restClient
                    .post()
                    .uri(URI.create(uri))
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(file.toMultipartBody())
                    .retrieve()
                    .body<UUID>()

            if (response == null) {
                log.debug(
                    "Multipart file upload returned empty response body, attempt={}, uri={}, file={}",
                    attempt,
                    uri,
                    file.toDebugLogString(),
                )
                throw MultipartFileUploadException(file, "Empty response body")
            }

            log.debug(
                "Multipart file upload succeeded, attempt={}, uri={}, fileId={}, file={}",
                attempt,
                uri,
                response,
                file.toDebugLogString(),
            )
            return response
        } catch (ex: RestClientResponseException) {
            val status = ex.statusCode.value()
            val statusText = ex.statusText.ifBlank { "Unknown status" }
            log.debug(
                "Multipart file upload failed with HTTP response, attempt={}, uri={}, status={}, " +
                    "statusText={}, file={}",
                attempt,
                uri,
                status,
                statusText,
                file.toDebugLogString(),
            )
            throw MultipartFileUploadException(file, "HTTP $status $statusText", gatewayStatus = ex.gatewayStatus())
        } catch (ex: RestClientException) {
            log.debug(
                "Multipart file upload failed before receiving HTTP response, attempt={}, uri={}, " +
                    "exceptionType={}, message={}, file={}",
                attempt,
                uri,
                ex::class.qualifiedName,
                ex.message,
                file.toDebugLogString(),
                ex,
            )
            throw ex
        }
    }

    /**
     * Runs [upload] up to [MAX_ATTEMPTS] times while it fails on file-service's side, and gives the last failure to
     * [recover].
     */
    private fun withRetry(
        recover: (Throwable) -> Nothing,
        upload: (attempt: Int) -> UUID,
    ): UUID {
        var attempt = 0
        return try {
            retryTemplate.execute { upload(++attempt) }
        } catch (e: RetryException) {
            recover(e.cause)
        }
    }

    internal fun recover(
        ex: Throwable,
        file: File,
    ): Nothing {
        val message =
            when (ex) {
                is FileUploadException -> ex.message
                is RestClientResponseException -> ex.toHttpStatusMessage()
                else -> ex.message
            } ?: "Unknown error"

        log.debug(
            "File upload failed, gatewayStatus={}, failureType={}, message={}, file={}",
            ex.gatewayStatus(),
            ex::class.qualifiedName,
            message,
            file.toDebugLogString(),
        )

        throw FileUploadException(
            file = file,
            postResponse = message,
            cause = ex.safeCauseForFileUpload(),
            gatewayStatus = ex.gatewayStatus(),
        )
    }

    internal fun recover(
        ex: Throwable,
        file: MultipartFileUpload,
    ): Nothing {
        val message =
            when (ex) {
                is MultipartFileUploadException -> ex.message
                is RestClientResponseException -> ex.toHttpStatusMessage()
                else -> ex.message
            } ?: "Unknown error"

        log.debug(
            "Multipart file upload failed, gatewayStatus={}, failureType={}, message={}, file={}",
            ex.gatewayStatus(),
            ex::class.qualifiedName,
            message,
            file.toDebugLogString(),
        )

        throw MultipartFileUploadException(
            file = file,
            postResponse = message,
            cause = ex.safeCauseForFileUpload(),
            gatewayStatus = ex.gatewayStatus(),
        )
    }

    private fun fileServiceUri(): String = fileServiceUrl.trimEnd('/') + "/api/intern-klient/filer"

    private fun File.toDebugLogString(): String =
        "base64ContentLength=${base64Contents.length}, " +
            "estimatedContentLengthBytes=${estimatedContentLengthBytes()}"

    private fun MultipartFileUpload.toDebugLogString(): String =
        "contentLength=${multipartFile.size}, " +
            "contentType=${multipartFile.contentType}"

    private fun MultipartFileUpload.toMultipartBody(): MultiValueMap<String, Any> {
        val body = LinkedMultiValueMap<String, Any>()
        body.add("metadata", HttpEntity(toMetadata(), metadataHeaders()))
        body.add("file", HttpEntity(toResource(), fileHeaders()))
        return body
    }

    private fun MultipartFileUpload.toMetadata(): FileUploadMetadata =
        FileUploadMetadata(
            name = name,
            sourceApplicationId = sourceApplicationId,
            sourceApplicationInstanceId = sourceApplicationInstanceId,
            type = type.toString(),
            encoding = encoding,
        )

    private fun MultipartFileUpload.toResource(): InputStreamResource = MultipartFileUploadResource(this)

    private fun MultipartFileUpload.fileHeaders(): HttpHeaders =
        HttpHeaders().apply {
            contentType = type
            contentDisposition =
                ContentDisposition
                    .formData()
                    .name("file")
                    .filename(name, StandardCharsets.UTF_8)
                    .build()
        }

    private fun metadataHeaders(): HttpHeaders =
        HttpHeaders().apply {
            contentType = MediaType.APPLICATION_JSON
        }

    private fun File.estimatedContentLengthBytes(): Long {
        val contentLength = base64Contents.length
        if (contentLength == 0) {
            return 0
        }

        val padding =
            when {
                base64Contents.endsWith("==") -> 2
                base64Contents.endsWith("=") -> 1
                else -> 0
            }

        return (contentLength * 3L / 4) - padding
    }

    private fun RestClientResponseException.toHttpStatusMessage(): String =
        "HTTP ${statusCode.value()} ${statusText.ifBlank { "Unknown status" }}"

    private fun Throwable.safeCauseForFileUpload(): Throwable? = takeUnless { it is RestClientResponseException }

    private data class FileUploadMetadata(
        val name: String,
        val sourceApplicationId: Long,
        val sourceApplicationInstanceId: String,
        val type: String,
        val encoding: String,
    )

    private class MultipartFileUploadResource(
        private val file: MultipartFileUpload,
    ) : InputStreamResource(file.multipartFile.inputStream) {
        override fun getFilename(): String = file.name

        override fun contentLength(): Long = file.multipartFile.size

        override fun getDescription(): String = "Multipart file upload resource"
    }

    private companion object {
        private const val MAX_ATTEMPTS = 5

        // Upload failures are thrown as FileUploadException or MultipartFileUploadException, others as
        // RestClientException. Only failures on file-service's side (502) are retried.
        private val retryTemplate =
            RetryTemplate(
                RetryPolicy
                    .builder()
                    .maxRetries(MAX_ATTEMPTS - 1L)
                    .delay(Duration.ofSeconds(1))
                    .multiplier(2.0)
                    .maxDelay(Duration.ofSeconds(30))
                    .predicate { it.isRetryable() }
                    .build(),
            )
        private val log = LoggerFactory.getLogger(FileClient::class.java)

        /**
         * 400 and 413 are caused by the client's file. Other 4xx are caused by the call between gateway and
         * file-service. Everything else means file-service failed or could not be reached.
         */
        private fun RestClientResponseException.gatewayStatus(): HttpStatus =
            when {
                statusCode.value() == 400 -> HttpStatus.UNPROCESSABLE_CONTENT
                statusCode.value() == 413 -> HttpStatus.CONTENT_TOO_LARGE
                statusCode.is4xxClientError -> HttpStatus.INTERNAL_SERVER_ERROR
                else -> HttpStatus.BAD_GATEWAY
            }

        private fun Throwable.isRetryable(): Boolean =
            (this is RestClientException || this is FileUploadException || this is MultipartFileUploadException) &&
                gatewayStatus() == HttpStatus.BAD_GATEWAY

        private fun Throwable.gatewayStatus(): HttpStatus =
            when (this) {
                is FileUploadException -> gatewayStatus
                is MultipartFileUploadException -> gatewayStatus
                is RestClientResponseException -> gatewayStatus()
                else -> HttpStatus.BAD_GATEWAY
            }
    }
}
