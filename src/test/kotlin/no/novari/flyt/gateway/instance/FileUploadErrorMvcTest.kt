package no.novari.flyt.gateway.instance

import no.novari.flyt.gateway.instance.error.GlobalExceptionHandler
import no.novari.flyt.gateway.instance.model.File
import no.novari.flyt.gateway.instance.model.instance.InstanceObject
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.test.web.client.ExpectedCount
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.client.RestClient
import java.util.UUID

/** The file chain gateway → file-service, as the gateway's client sees it. */
class FileUploadErrorMvcTest {
    private val restClientBuilder = RestClient.builder()
    private val fileService = MockRestServiceServer.bindTo(restClientBuilder).build()

    private val instanceProcessor =
        InstanceProcessor(
            intgrConfClient = mock(),
            instanceValidationService = mock { on { validate(any()) } doReturn null },
            receivedInstanceEventProducerService = mock(),
            instanceErrorEventProducerService = mock(),
            flytSecurityProperties = flytSecurityProperties(),
            fileClient = FileClient(restClientBuilder.build(), "http://file-service"),
            sourceApplicationIntegrationIdFunction = { "integration" },
            sourceApplicationInstanceIdFunction = { "instance" },
            instanceMapper = FileUploadingMapper(),
        ).apply { checkIntegrationExists = false }

    private val mockMvc: MockMvc =
        MockMvcBuilders
            .standaloneSetup(TestController(instanceProcessor))
            .setControllerAdvice(GlobalExceptionHandler())
            .build()

    @Test
    fun `file rejected by file-service gives 422 with ErrorResponse after one attempt`() {
        fileService
            .expect(ExpectedCount.once(), requestTo(FILE_SERVICE_URL))
            .andRespond(withStatus(HttpStatus.BAD_REQUEST))

        mockMvc
            .perform(post(PATH))
            .andExpect(status().isUnprocessableContent)
            .andExpect(jsonPath("$.status").value(422))
            .andExpect(jsonPath("$.error").value("Unprocessable Content"))
            .andExpect(jsonPath("$.message").value(containsString("HTTP 400")))
            .andExpect(jsonPath("$.path").value(PATH))
        fileService.verify()
    }

    @Test
    fun `rejected call between gateway and file-service gives 500 after one attempt`() {
        fileService
            .expect(ExpectedCount.once(), requestTo(FILE_SERVICE_URL))
            .andRespond(withStatus(HttpStatus.FORBIDDEN))

        mockMvc
            .perform(post(PATH))
            .andExpect(status().isInternalServerError)
            .andExpect(jsonPath("$.status").value(500))
            .andExpect(jsonPath("$.path").value(PATH))
        fileService.verify()
    }

    @RestController
    class TestController(
        private val instanceProcessor: InstanceProcessor<Any>,
    ) {
        @PostMapping(PATH)
        fun post(): ResponseEntity<Void> = instanceProcessor.processInstance(Any())
    }

    private class FileUploadingMapper : InstanceMapper<Any> {
        override fun map(
            sourceApplicationId: Long,
            incomingInstance: Any,
            persistFile: (File) -> UUID,
        ): InstanceObject {
            persistFile(
                File(
                    name = "a.pdf",
                    sourceApplicationId = sourceApplicationId,
                    sourceApplicationInstanceId = "instance",
                    type = MediaType.APPLICATION_PDF,
                    encoding = "base64",
                    base64Contents = "dGVzdA==",
                ),
            )
            return mock()
        }
    }

    private companion object {
        const val PATH = "/api/test/instances"
        const val FILE_SERVICE_URL = "http://file-service/api/intern-klient/filer"
    }
}
