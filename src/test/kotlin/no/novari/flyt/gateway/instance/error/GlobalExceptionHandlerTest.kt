package no.novari.flyt.gateway.instance.error

import jakarta.servlet.ServletException
import jakarta.validation.ConstraintViolationException
import org.apache.catalina.connector.ClientAbortException
import org.apache.tomcat.util.http.fileupload.FileUploadException
import org.apache.tomcat.util.http.fileupload.InvalidFileNameException
import org.apache.tomcat.util.http.fileupload.MultipartStream
import org.apache.tomcat.util.http.fileupload.impl.IOFileUploadException
import org.apache.tomcat.util.http.fileupload.impl.InvalidContentTypeException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.multipart.MultipartException
import java.io.EOFException
import java.io.IOException
import java.net.SocketException

/** Cause chains from the multipart parsers, including server failures that an HTTP test cannot produce. */
class GlobalExceptionHandlerTest {
    @ParameterizedTest(name = "{0} gives {2}")
    @MethodSource("causes")
    fun `multipart failure gets the status of its cause chain`(
        case: String,
        cause: Throwable?,
        expectedStatus: HttpStatus,
    ) {
        val response =
            GlobalExceptionHandler().handleMultipart(
                MultipartException("failed", cause),
                MockHttpServletRequest(),
                MockHttpServletResponse(),
            )

        assertThat(response?.statusCode).isEqualTo(expectedStatus)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("handlers")
    fun `no error body once the response is committed`(
        case: String,
        handle: (GlobalExceptionHandler, MockHttpServletResponse) -> ResponseEntity<Any>?,
    ) {
        val response = MockHttpServletResponse().apply { setCommitted(true) }

        assertThat(handle(GlobalExceptionHandler(), response)).isNull()
    }

    private companion object {
        val request = MockHttpServletRequest()

        @JvmStatic
        fun handlers() =
            listOf<Pair<String, (GlobalExceptionHandler, MockHttpServletResponse) -> ResponseEntity<Any>?>>(
                "unexpected error" to { handler, response ->
                    handler.handleGeneric(IllegalStateException("boom"), request, response)
                },
                "client abort" to { handler, response ->
                    handler.handleGeneric(IllegalStateException(ClientAbortException()), request, response)
                },
                "malformed multipart" to { handler, response ->
                    handler.handleMultipart(MultipartException("failed"), request, response)
                },
                "constraint violation" to { handler, response ->
                    handler.handleConstraintViolation(ConstraintViolationException(emptySet()), request, response)
                },
            ).map { (case, handle) -> Arguments.of(case, handle) }

        @JvmStatic
        fun causes() =
            listOf(
                Arguments.of("no cause", null, HttpStatus.BAD_REQUEST),
                Arguments.of("no boundary", FileUploadException("no boundary"), HttpStatus.BAD_REQUEST),
                Arguments.of(
                    "too long boundary",
                    InvalidContentTypeException("too long", IllegalArgumentException("buffer")),
                    HttpStatus.BAD_REQUEST,
                ),
                Arguments.of(
                    "truncated body",
                    IOFileUploadException("failed", MultipartStream.MalformedStreamException("ended")),
                    HttpStatus.BAD_REQUEST,
                ),
                Arguments.of(
                    "invalid file name",
                    ServletException(InvalidFileNameException("a\u0000", "invalid")),
                    HttpStatus.BAD_REQUEST,
                ),
                Arguments.of(
                    "bad header",
                    IllegalArgumentException(NumberFormatException("Z")),
                    HttpStatus.BAD_REQUEST,
                ),
                Arguments.of(
                    "disk failure while copying",
                    IOFileUploadException("failed", IOException("No space left on device")),
                    HttpStatus.INTERNAL_SERVER_ERROR,
                ),
                Arguments.of(
                    "disk failure while parsing",
                    FileUploadException("failed", IOException("No space left on device")),
                    HttpStatus.INTERNAL_SERVER_ERROR,
                ),
                Arguments.of(
                    "missing upload folder",
                    IOException("invalid location"),
                    HttpStatus.INTERNAL_SERVER_ERROR,
                ),
                Arguments.of(
                    "client disconnected",
                    IOFileUploadException("failed", ClientAbortException(EOFException())),
                    HttpStatus.BAD_REQUEST,
                ),
                Arguments.of(
                    "upstream broken pipe",
                    IOFileUploadException("failed", SocketException("Broken pipe")),
                    HttpStatus.INTERNAL_SERVER_ERROR,
                ),
                Arguments.of("out of memory", OutOfMemoryError(), HttpStatus.INTERNAL_SERVER_ERROR),
                Arguments.of("unknown failure", IllegalStateException("config"), HttpStatus.INTERNAL_SERVER_ERROR),
            )
    }
}
