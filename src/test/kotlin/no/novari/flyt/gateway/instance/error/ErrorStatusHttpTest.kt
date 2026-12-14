package no.novari.flyt.gateway.instance.error

import jakarta.validation.Constraint
import jakarta.validation.ConstraintDefinitionException
import jakarta.validation.ConstraintValidator
import jakarta.validation.ConstraintValidatorContext
import jakarta.validation.ConstraintViolationException
import jakarta.validation.Payload
import jakarta.validation.UnexpectedTypeException
import jakarta.validation.Valid
import jakarta.validation.Validator
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraintvalidation.SupportedValidationTarget
import jakarta.validation.constraintvalidation.ValidationTarget
import no.novari.flyt.gateway.instance.config.MultipartConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.SpringBootConfiguration
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.http.converter.autoconfigure.HttpMessageConvertersAutoConfiguration
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration
import org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.core.io.ByteArrayResource
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory
import org.springframework.util.LinkedMultiValueMap
import org.springframework.util.unit.DataSize
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RequestPart
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.RestClient
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.Socket
import java.time.Duration
import kotlin.reflect.KClass

/** The error matrix of the gateways' advice and size filter, through a real Tomcat that parses multipart. */
@ExtendWith(OutputCaptureExtension::class)
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    classes = [ErrorStatusHttpTest.TestApplication::class],
    properties = [
        "novari.flyt.gateway-starter.max-request-size=16KB",
        "spring.servlet.multipart.max-file-size=1KB",
        // Differs from Jackson's default, so the test shows which JsonMapper writes an error.
        "spring.jackson.datatype.datetime.write-dates-as-timestamps=true",
    ],
)
class ErrorStatusHttpTest(
    @param:LocalServerPort private val port: Int,
) {
    private val restClient = RestClient.builder().requestFactory(HttpComponentsClientHttpRequestFactory()).build()

    @ParameterizedTest(name = "{0} {1} gives {3}")
    @CsvSource(
        delimiter = ';',
        nullValues = ["-"],
        value = [
            "GET;    /unknown;           -;                 404",
            "DELETE; /json;              -;                 405",
            "POST;   /json;              text/plain;        415",
            "POST;   /json;              application/json;  400",
            "GET;    /items/abc;         -;                 400",
            "GET;    /min?n=0;           -;                 400",
            "GET;    /min;               -;                 400",
            "GET;    /status;            -;                 422",
            "GET;    /constraint-violation; -;              400",
            "GET;    /constraint-definition; -;             500",
            "GET;    /return-value;      -;                 500",
            "GET;    /unexpected-type;   -;                 500",
            "GET;    /boom;              -;                 500",
            "GET;    /unwritable;        -;                 500",
            "POST;   /multipart;         multipart/form-data; 400",
        ],
    )
    fun `errors give the right status and an ErrorResponse`(
        method: String,
        path: String,
        contentType: String?,
        expectedStatus: Int,
    ) {
        val response = exchange(HttpMethod.valueOf(method), path, contentType?.let(MediaType::parseMediaType), "{")

        assertThat(response.status.value()).isEqualTo(expectedStatus)
        assertErrorResponse(response, path.substringBefore('?'))
    }

    @Test
    fun `unsupported method gives the Allow header`() {
        val response = exchange(HttpMethod.DELETE, "/json")

        assertThat(response.headers.allow).containsExactly(HttpMethod.POST)
    }

    @Test
    fun `invalid body gives the constraint message`() {
        val response = exchange(HttpMethod.POST, "/json", MediaType.APPLICATION_JSON, """{"name":""}""")

        assertThat(response.status).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(response.body?.get("message")?.asString()).isEqualTo("name must not be blank")
    }

    @Test
    fun `missing JSON field gives its name`() {
        val response = exchange(HttpMethod.POST, "/json", MediaType.APPLICATION_JSON, "{}")

        assertThat(response.status).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(response.body?.get("message")?.asString()).isEqualTo("Mangler påkrevd felt: name")
    }

    @Test
    fun `response status exception keeps its reason`() {
        val response = exchange(HttpMethod.GET, "/status")

        assertThat(response.body?.get("message")?.asString()).isEqualTo("Rejected")
    }

    @Test
    fun `status outside HttpStatus keeps its code and gets an ErrorResponse`() {
        val response = exchange(HttpMethod.GET, "/nonstandard-status")

        assertThat(response.status.value()).isEqualTo(499)
        assertThat(response.body?.get("status")?.asInt()).isEqualTo(499)
        assertThat(response.body?.get("message")?.asString()).isEqualTo("Client closed request")
        assertThat(response.body?.get("path")?.asString()).isEqualTo("/nonstandard-status")
    }

    @Test
    fun `unexpected error does not leak its message`() {
        val response = exchange(HttpMethod.GET, "/boom")

        assertThat(response.body?.get("message")?.asString()).isEqualTo("En uventet feil oppsto. Prøv igjen senere.")
    }

    @Test
    fun `failure inside the base class is logged`(output: CapturedOutput) {
        exchange(HttpMethod.GET, "/unwritable")

        assertThat(output.out).contains("Unexpected error while handling request: /unwritable")
    }

    @Test
    fun `truncated multipart gives 400`() {
        val contentType = MediaType.parseMediaType("multipart/form-data;boundary=b")
        val body = "--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.pdf\"\r\n\r\nabc"

        val response = exchange(HttpMethod.POST, "/multipart", contentType, body.toByteArray())

        assertThat(response.status).isEqualTo(HttpStatus.BAD_REQUEST)
        assertErrorResponse(response, "/multipart")
    }

    @Test
    fun `file above the multipart limit gives 413`() {
        val body = LinkedMultiValueMap<String, Any>()
        body.add("file", HttpEntity(NamedResource(ByteArray(4 * 1024) { 1 }), HttpHeaders()))

        val response = exchange(HttpMethod.POST, "/multipart", MediaType.MULTIPART_FORM_DATA, body)

        assertThat(response.status).isEqualTo(HttpStatus.CONTENT_TOO_LARGE)
        assertErrorResponse(response, "/multipart")
    }

    @Test
    fun `method validation names the parameter`() {
        val response = exchange(HttpMethod.GET, "/min?n=0")

        assertThat(response.body?.get("message")?.asString()).isEqualTo("n: must be greater than or equal to 1")
    }

    // Spring 7.1 throws only when a single parameter fails, so a cross-parameter violation shows up next to one.
    @Test
    fun `cross-parameter violation is in the message`() {
        val response = exchange(HttpMethod.GET, "/range?from=-1&to=-5")

        assertThat(response.status).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(response.body?.get("message")?.asString())
            .isEqualTo("from: must be greater than or equal to 0; from must not be after to")
    }

    @Test
    fun `constraint violation names the property`() {
        val response = exchange(HttpMethod.GET, "/constraint-violation")

        assertThat(response.body?.get("message")?.asString()).isEqualTo("n: must be greater than or equal to 1")
    }

    @Test
    fun `size filter uses the application's JSON settings`() {
        val filtered =
            exchange(HttpMethod.POST, "/json", MediaType.APPLICATION_JSON, ByteArray(32 * 1024) { ' '.code.toByte() })
        val advised = exchange(HttpMethod.GET, "/status")

        assertThat(advised.body?.get("timestamp")?.isNumber).isTrue()
        assertThat(filtered.body?.get("timestamp")?.isNumber).isTrue()
    }

    @Test
    fun `invalid controller result gives 500 and is logged`(output: CapturedOutput) {
        val response = exchange(HttpMethod.GET, "/invalid-result")

        assertThat(response.status).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR)
        assertThat(output.out).contains("Unexpected error while handling request: /invalid-result")
    }

    @Test
    fun `server error thrown on purpose is not logged again`(output: CapturedOutput) {
        val response = exchange(HttpMethod.GET, "/server-error")

        assertThat(response.status).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR)
        assertThat(output.out).doesNotContain("Unexpected error while handling request: /server-error")
    }

    @Test
    fun `failure after the response is committed is logged`(output: CapturedOutput) {
        runCatching { exchange(HttpMethod.GET, "/committed") }

        assertThat(output.out).contains("Unexpected error while handling request: /committed")
    }

    @Test
    fun `client that disconnects during an upload is not logged as an error`(output: CapturedOutput) {
        Socket("localhost", port).use { socket ->
            val head =
                "POST /multipart HTTP/1.1\r\nHost: localhost\r\nContent-Type: multipart/form-data; boundary=b\r\n" +
                    "Content-Length: 8000\r\n\r\n--b\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a\"\r\n\r\nabc"
            socket.getOutputStream().write(head.toByteArray())
            socket.getOutputStream().flush()
        }

        await().atMost(Duration.ofSeconds(5)).untilAsserted {
            assertThat(output.out).contains("Client disconnected while handling request: /multipart")
        }
        assertThat(output.out).doesNotContain("Unexpected error while handling request: /multipart")
    }

    @Test
    fun `body above the request limit gives 413`() {
        val response =
            exchange(HttpMethod.POST, "/json", MediaType.APPLICATION_JSON, ByteArray(32 * 1024) { ' '.code.toByte() })

        assertThat(response.status).isEqualTo(HttpStatus.CONTENT_TOO_LARGE)
        assertErrorResponse(response, "/json")
    }

    private fun assertErrorResponse(
        response: Response,
        path: String,
    ) {
        assertThat(response.headers.contentType?.isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue()
        val body = response.body
        assertThat(body?.get("status")?.asInt()).isEqualTo(response.status.value())
        assertThat(body?.get("error")?.asString()).isEqualTo(HttpStatus.valueOf(response.status.value()).reasonPhrase)
        assertThat(body?.get("path")?.asString()).isEqualTo(path)
        assertThat(body?.get("timestamp")).isNotNull
        assertThat(body?.has("message")).isTrue()
    }

    private fun exchange(
        method: HttpMethod,
        path: String,
        contentType: MediaType? = null,
        body: Any? = null,
    ): Response {
        val request = restClient.method(method).uri("http://localhost:$port$path")
        contentType?.let(request::contentType)
        if (contentType != null) body?.let(request::body)
        return request.exchange { _, response ->
            val bytes = response.body.readAllBytes()
            Response(
                status = response.statusCode,
                headers = response.headers,
                body = bytes.takeIf { it.isNotEmpty() }?.let { jsonMapper.readTree(it) },
            )
        }
    }

    private class NamedResource(
        bytes: ByteArray,
    ) : ByteArrayResource(bytes) {
        override fun getFilename(): String = "a.pdf"
    }

    private data class Response(
        val status: HttpStatusCode,
        val headers: HttpHeaders,
        val body: JsonNode?,
    )

    data class Payload(
        @field:NotBlank(message = "name must not be blank")
        val name: String,
    )

    data class Limits(
        @field:Min(1)
        val n: Int,
    )

    // The first value fills the response buffer, so the response is committed when the second one fails.
    class CommittedThenFailing {
        val first: String = "x".repeat(64 * 1024)
        val second: String get() = throw IllegalStateException("cannot write")
    }

    class Unwritable {
        val value: String get() = throw IllegalStateException("cannot write")
    }

    @Target(AnnotationTarget.FUNCTION)
    @Retention(AnnotationRetention.RUNTIME)
    @Constraint(validatedBy = [OrderedRangeValidator::class])
    annotation class OrderedRange(
        val message: String = "from must not be after to",
        val groups: Array<KClass<*>> = [],
        val payload: Array<KClass<out Payload>> = [],
    )

    @SupportedValidationTarget(ValidationTarget.PARAMETERS)
    class OrderedRangeValidator : ConstraintValidator<OrderedRange, Array<Any?>> {
        override fun isValid(
            value: Array<Any?>,
            context: ConstraintValidatorContext,
        ): Boolean = (value[0] as Int) <= (value[1] as Int)
    }

    @Validated
    open class TestService {
        // A broken result is a mistake in the gateway, not in the request.
        @Min(1)
        open fun count(): Int = 0
    }

    @RestController
    class TestController(
        private val validator: Validator,
        private val service: TestService,
    ) {
        @OrderedRange
        @GetMapping("/range")
        fun range(
            // Spring MVC validates the method only when a parameter has a constraint.
            @RequestParam @Min(0) from: Int,
            @RequestParam to: Int,
        ): Int = to - from

        @GetMapping("/return-value")
        fun returnValue(): Int = service.count()

        // Spring MVC validates the result itself and throws HandlerMethodValidationException with 500.
        @Min(1)
        @GetMapping("/invalid-result")
        fun invalidResult(): Int = 0

        @PostMapping("/json", consumes = [MediaType.APPLICATION_JSON_VALUE])
        fun json(
            @RequestBody @Valid payload: Payload,
        ): String = payload.name

        @GetMapping("/items/{id}")
        fun item(
            @PathVariable id: Long,
        ): Long = id

        @GetMapping("/min")
        fun min(
            @RequestParam @Min(1) n: Int,
        ): Int = n

        @PostMapping("/multipart")
        fun multipart(
            @RequestPart file: MultipartFile,
        ): Long = file.size

        @GetMapping("/status")
        fun status(): String = throw ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "Rejected")

        // The processors log and then throw this.
        @GetMapping("/server-error")
        fun serverError(): String =
            throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "General system error")

        @GetMapping("/nonstandard-status")
        fun nonstandardStatus(): String =
            throw ResponseStatusException(HttpStatusCode.valueOf(499), "Client closed request")

        @GetMapping("/constraint-violation")
        fun constraintViolation(): String = throw ConstraintViolationException(validator.validate(Limits(0)))

        @GetMapping("/constraint-definition")
        fun constraintDefinition(): String = throw ConstraintDefinitionException("invalid constraint")

        @GetMapping("/committed")
        fun committed(): CommittedThenFailing = CommittedThenFailing()

        @GetMapping("/unexpected-type")
        fun unexpectedType(): String = throw UnexpectedTypeException("no validator for type")

        // Jackson fails while writing the response, which gives HttpMessageNotWritableException.
        @GetMapping("/unwritable")
        fun unwritable(): Unwritable = Unwritable()

        @GetMapping("/boom")
        fun boom(): String = throw IllegalStateException("secret detail")
    }

    @SpringBootConfiguration
    @ImportAutoConfiguration(
        TomcatServletWebServerAutoConfiguration::class,
        DispatcherServletAutoConfiguration::class,
        WebMvcAutoConfiguration::class,
        ErrorMvcAutoConfiguration::class,
        HttpMessageConvertersAutoConfiguration::class,
        JacksonAutoConfiguration::class,
        ValidationAutoConfiguration::class,
        MultipartConfiguration::class,
    )
    class TestApplication {
        @Bean
        fun testService() = TestService()

        @Bean
        fun testController(
            validator: Validator,
            testService: TestService,
        ) = TestController(validator, testService)

        @Bean
        fun globalExceptionHandler() = GlobalExceptionHandler()

        @Bean
        fun requestSizeLimitFilter(jsonMapper: JsonMapper) =
            RequestSizeLimitFilter(DataSize.ofKilobytes(16), jsonMapper)
    }

    private companion object {
        val jsonMapper = JsonMapper()
    }
}
