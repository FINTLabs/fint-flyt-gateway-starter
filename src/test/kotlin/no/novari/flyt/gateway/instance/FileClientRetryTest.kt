package no.novari.flyt.gateway.instance

import no.novari.flyt.gateway.instance.exception.FileUploadException
import no.novari.flyt.gateway.instance.exception.MultipartFileUploadException
import no.novari.flyt.gateway.instance.model.File
import no.novari.flyt.gateway.instance.model.MultipartFileUpload
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.web.client.ExpectedCount
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import java.util.UUID

class FileClientRetryTest {
    private val builder = RestClient.builder()
    private val server = MockRestServiceServer.bindTo(builder).build()
    private val fileClient = FileClient(builder.build(), "http://file-service")

    @Test
    fun `retries a failed upload`() {
        val fileId = UUID.randomUUID()
        server.expect(requestTo(URL)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE))
        server
            .expect(requestTo(URL))
            .andRespond(withSuccess("\"$fileId\"", MediaType.APPLICATION_JSON))

        assertThat(fileClient.postFile(file())).isEqualTo(fileId)
        server.verify()
    }

    @Test
    fun `gives FileUploadException after 5 attempts`() {
        server.expect(ExpectedCount.times(5), requestTo(URL)).andRespond(withStatus(HttpStatus.BAD_GATEWAY))

        val exception = assertThrows<FileUploadException> { fileClient.postFile(file()) }

        assertThat(exception).hasMessageContaining("HTTP 502")
        assertThat(exception.gatewayStatus).isEqualTo(HttpStatus.BAD_GATEWAY)
        server.verify()
    }

    @ParameterizedTest(name = "file-service {0} gives gateway {1} after one attempt")
    @CsvSource(
        "BAD_REQUEST, UNPROCESSABLE_CONTENT",
        "CONTENT_TOO_LARGE, CONTENT_TOO_LARGE",
        "UNAUTHORIZED, INTERNAL_SERVER_ERROR",
        "FORBIDDEN, INTERNAL_SERVER_ERROR",
        "NOT_FOUND, INTERNAL_SERVER_ERROR",
        "METHOD_NOT_ALLOWED, INTERNAL_SERVER_ERROR",
        "UNSUPPORTED_MEDIA_TYPE, INTERNAL_SERVER_ERROR",
    )
    fun `does not retry client errors`(
        fileServiceStatus: HttpStatus,
        gatewayStatus: HttpStatus,
    ) {
        server.expect(ExpectedCount.once(), requestTo(URL)).andRespond(withStatus(fileServiceStatus))

        val exception = assertThrows<FileUploadException> { fileClient.postFile(file()) }

        assertThat(exception.gatewayStatus).isEqualTo(gatewayStatus)
        server.verify()
    }

    @Test
    fun `does not retry a multipart upload that file-service rejects`() {
        server.expect(ExpectedCount.once(), requestTo(URL)).andRespond(withStatus(HttpStatus.BAD_REQUEST))
        val upload =
            MultipartFileUpload(
                name = "a.pdf",
                sourceApplicationId = 123L,
                sourceApplicationInstanceId = "instance",
                type = MediaType.APPLICATION_PDF,
                encoding = "binary",
                multipartFile = MockMultipartFile("file", "a.pdf", MediaType.APPLICATION_PDF_VALUE, ByteArray(1)),
            )

        val exception = assertThrows<MultipartFileUploadException> { fileClient.postFile(upload) }

        assertThat(exception.gatewayStatus).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT)
        server.verify()
    }

    private fun file() =
        File(
            name = "a.pdf",
            sourceApplicationId = 123L,
            sourceApplicationInstanceId = "instance",
            type = MediaType.APPLICATION_PDF,
            encoding = "base64",
            base64Contents = "dGVzdA==",
        )

    private companion object {
        const val URL = "http://file-service/api/intern-klient/filer"
    }
}
