package no.novari.flyt.gateway.instance

import no.novari.flyt.gateway.instance.exception.MultipartFileUploadException
import no.novari.flyt.gateway.instance.kafka.InstanceErrorEventProducerService
import no.novari.flyt.gateway.instance.kafka.ReceivedInstanceEventProducerService
import no.novari.flyt.gateway.instance.model.Integration
import no.novari.flyt.gateway.instance.model.MultipartFileReference
import no.novari.flyt.gateway.instance.model.MultipartFileUpload
import no.novari.flyt.gateway.instance.model.instance.InstanceObject
import no.novari.flyt.gateway.instance.validation.InstanceValidationService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mock
import org.mockito.Mockito.never
import org.mockito.MockitoAnnotations
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockMultipartFile
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import kotlin.test.assertEquals

class MultipartInstanceProcessorTest {
    @Mock
    private lateinit var intgrConfClient: IntgrConfClient

    @Mock
    private lateinit var instanceValidationService: InstanceValidationService

    @Mock
    private lateinit var receivedInstanceEventProducerService: ReceivedInstanceEventProducerService

    @Mock
    private lateinit var instanceErrorEventProducerService: InstanceErrorEventProducerService

    @Mock
    private lateinit var fileClient: FileClient

    @Mock
    private lateinit var sourceApplicationIntegrationIdFunction: (Any) -> String

    @Mock
    private lateinit var sourceApplicationInstanceIdFunction: (Any) -> String

    @Mock
    private lateinit var multipartInstanceMapper: MultipartInstanceMapper<Any>

    @Mock
    private lateinit var instanceObject: InstanceObject

    private lateinit var multipartInstanceProcessor: MultipartInstanceProcessor<Any>

    @BeforeEach
    fun setUp() {
        MockitoAnnotations.openMocks(this)

        val mockIntegration = mock<Integration>()
        whenever(mockIntegration.id).thenReturn(1L)
        whenever(mockIntegration.state).thenReturn(Integration.State.ACTIVE)
        whenever(intgrConfClient.getIntegration(any()))
            .thenReturn(mockIntegration)

        whenever(sourceApplicationIntegrationIdFunction.invoke(any()))
            .thenReturn("integrationId")
        whenever(sourceApplicationInstanceIdFunction.invoke(any()))
            .thenReturn("instanceId")

        whenever(instanceValidationService.validate(any())).thenReturn(null)

        multipartInstanceProcessor =
            MultipartInstanceProcessor(
                intgrConfClient = intgrConfClient,
                instanceValidationService = instanceValidationService,
                receivedInstanceEventProducerService = receivedInstanceEventProducerService,
                instanceErrorEventProducerService = instanceErrorEventProducerService,
                flytSecurityProperties = flytSecurityProperties(),
                fileClient = fileClient,
                sourceApplicationIntegrationIdFunction = sourceApplicationIntegrationIdFunction,
                sourceApplicationInstanceIdFunction = sourceApplicationInstanceIdFunction,
                multipartInstanceMapper = multipartInstanceMapper,
            )
    }

    @Test
    fun shouldProcessMultipartInstanceAndPostFileSuccessfully() {
        val fileId = UUID.randomUUID()
        whenever(fileClient.postFile(any<MultipartFileUpload>())).thenReturn(fileId)

        whenever(multipartInstanceMapper.map(any(), any(), any())).thenAnswer { invocation ->
            val persistFile = invocation.getArgument<(MultipartFileReference) -> UUID>(2)
            val persistedFileId =
                persistFile(
                    MultipartFileReference(
                        partName = "document",
                        fileName = "document.pdf",
                        type = MediaType.APPLICATION_PDF,
                    ),
                )
            assertEquals(fileId, persistedFileId)
            instanceObject
        }

        val incoming = Any()
        val multipartFile =
            MockMultipartFile(
                "document",
                "document.pdf",
                MediaType.APPLICATION_PDF_VALUE,
                "test".toByteArray(),
            )

        val result = multipartInstanceProcessor.processInstance(incoming, listOf(multipartFile))

        assertEquals(ResponseEntity.accepted().build(), result)
        val fileUploadCaptor = argumentCaptor<MultipartFileUpload>()
        verify(fileClient, times(1)).postFile(fileUploadCaptor.capture())
        assertThat(fileUploadCaptor.firstValue.name).isEqualTo("document.pdf")
        assertThat(fileUploadCaptor.firstValue.sourceApplicationId).isEqualTo(1L)
        assertThat(fileUploadCaptor.firstValue.sourceApplicationInstanceId).isEqualTo("instanceId")
        assertThat(fileUploadCaptor.firstValue.type).isEqualTo(MediaType.APPLICATION_PDF)
        assertThat(fileUploadCaptor.firstValue.multipartFile).isSameAs(multipartFile)
        verify(receivedInstanceEventProducerService, times(1)).publish(any(), eq(instanceObject))
    }

    @Test
    fun shouldLinkMetadataToCorrectFilePartWhenPartNameIsShared() {
        val fileId = UUID.randomUUID()
        whenever(fileClient.postFile(any<MultipartFileUpload>())).thenReturn(fileId)

        whenever(multipartInstanceMapper.map(any(), any(), any())).thenAnswer { invocation ->
            val persistFile = invocation.getArgument<(MultipartFileReference) -> UUID>(2)
            persistFile(
                MultipartFileReference(
                    partName = "documents",
                    fileName = "target.pdf",
                    originalFilename = "target-upload.pdf",
                    type = MediaType.APPLICATION_PDF,
                ),
            )
            instanceObject
        }

        val otherFile =
            MockMultipartFile(
                "documents",
                "other-upload.pdf",
                MediaType.APPLICATION_PDF_VALUE,
                "other".toByteArray(),
            )
        val targetFile =
            MockMultipartFile(
                "documents",
                "target-upload.pdf",
                MediaType.APPLICATION_PDF_VALUE,
                "target".toByteArray(),
            )

        multipartInstanceProcessor.processInstance(Any(), listOf(otherFile, targetFile))

        val fileUploadCaptor = argumentCaptor<MultipartFileUpload>()
        verify(fileClient).postFile(fileUploadCaptor.capture())
        assertThat(fileUploadCaptor.firstValue.name).isEqualTo("target.pdf")
        assertThat(fileUploadCaptor.firstValue.multipartFile).isSameAs(targetFile)
    }

    @Test
    fun shouldPublishRejectedEventWhenMultipartFilePartIsMissing() {
        whenever(multipartInstanceMapper.map(any(), any(), any())).thenAnswer { invocation ->
            val persistFile = invocation.getArgument<(MultipartFileReference) -> UUID>(2)
            persistFile(MultipartFileReference(partName = "missing-file"))
            instanceObject
        }

        val exception =
            assertThrows<ResponseStatusException> {
                multipartInstanceProcessor.processInstance(Any(), emptyList())
            }

        assertThat(exception.statusCode.value()).isEqualTo(422)
        assertThat(exception).hasMessageContaining("No multipart file part found")
        assertThat(exception).hasMessageNotContaining("missing-file")
        verify(instanceErrorEventProducerService, times(1)).publishInstanceRejectedErrorEvent(any(), any())
        verify(fileClient, never()).postFile(any<MultipartFileUpload>())
        verify(receivedInstanceEventProducerService, never()).publish(any(), any())
    }

    @Test
    fun `file rejection keeps its status when the error event cannot be published`() {
        val multipartFile = MockMultipartFile("document", "document.pdf", MediaType.APPLICATION_PDF_VALUE, ByteArray(1))
        whenever(fileClient.postFile(any<MultipartFileUpload>())).thenAnswer { invocation ->
            throw MultipartFileUploadException(
                invocation.getArgument(0),
                "HTTP 400",
                gatewayStatus = HttpStatus.UNPROCESSABLE_CONTENT,
            )
        }
        whenever(instanceErrorEventProducerService.publishMultipartFileUploadErrorEvent(any(), any()))
            .thenThrow(IllegalStateException("Kafka is down"))
        whenever(multipartInstanceMapper.map(any(), any(), any())).thenAnswer { invocation ->
            invocation
                .getArgument<(MultipartFileReference) -> UUID>(2)
                .invoke(MultipartFileReference(partName = "document"))
            instanceObject
        }

        val exception =
            assertThrows<ResponseStatusException> {
                multipartInstanceProcessor.processInstance(Any(), listOf(multipartFile))
            }

        assertThat(exception.statusCode).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT)
    }

    @Test
    fun `invalid media type from the instance rejects it with 422`() {
        whenever(multipartInstanceMapper.map(any(), any(), any())).thenAnswer { MediaType.parseMediaType("pdf") }

        val exception =
            assertThrows<ResponseStatusException> {
                multipartInstanceProcessor.processInstance(Any(), emptyList())
            }

        assertThat(exception.statusCode.value()).isEqualTo(422)
        verify(instanceErrorEventProducerService, times(1)).publishInstanceRejectedErrorEvent(any(), any())
        verify(receivedInstanceEventProducerService, never()).publish(any(), any())
    }

    @Test
    fun `invalid instance keeps 422 when the error event cannot be published`() {
        kafkaIsDown()
        whenever(
            instanceValidationService.validate(any()),
        ).thenReturn(listOf(InstanceValidationService.Error("f", "m")))

        assertStatus(HttpStatus.UNPROCESSABLE_CONTENT)
    }

    @Test
    fun `missing integration keeps 422 when the error event cannot be published`() {
        kafkaIsDown()
        whenever(intgrConfClient.getIntegration(any())).thenReturn(null)

        assertStatus(HttpStatus.UNPROCESSABLE_CONTENT)
    }

    @Test
    fun `deactivated integration keeps 422 when the error event cannot be published`() {
        kafkaIsDown()
        val deactivated = mock<Integration>()
        whenever(deactivated.state).thenReturn(Integration.State.DEACTIVATED)
        whenever(intgrConfClient.getIntegration(any())).thenReturn(deactivated)

        assertStatus(HttpStatus.UNPROCESSABLE_CONTENT)
    }

    @Test
    fun `invalid media type keeps 422 when the error event cannot be published`() {
        kafkaIsDown()
        whenever(multipartInstanceMapper.map(any(), any(), any())).thenAnswer { MediaType.parseMediaType("pdf") }

        assertStatus(HttpStatus.UNPROCESSABLE_CONTENT)
    }

    @Test
    fun `system error keeps 500 and its cause when the error event cannot be published`() {
        kafkaIsDown()
        val failure = IllegalStateException("Mapper failed")
        whenever(multipartInstanceMapper.map(any(), any(), any())).thenThrow(failure)

        assertThat(assertStatus(HttpStatus.INTERNAL_SERVER_ERROR).cause).isSameAs(failure)
    }

    private fun kafkaIsDown() {
        val down = IllegalStateException("Kafka is down")
        doThrow(down).whenever(instanceErrorEventProducerService).publishInstanceValidationErrorEvent(any(), any())
        doThrow(down).whenever(instanceErrorEventProducerService).publishInstanceRejectedErrorEvent(any(), any())
        doThrow(down).whenever(instanceErrorEventProducerService).publishNoIntegrationFoundErrorEvent(any(), any())
        doThrow(down).whenever(instanceErrorEventProducerService).publishIntegrationDeactivatedErrorEvent(any(), any())
        doThrow(down).whenever(instanceErrorEventProducerService).publishGeneralSystemErrorEvent(any())
    }

    private fun assertStatus(expected: HttpStatus): ResponseStatusException {
        val exception =
            assertThrows<ResponseStatusException> { multipartInstanceProcessor.processInstance(Any(), emptyList()) }
        assertThat(exception.statusCode).isEqualTo(expected)
        return exception
    }

    @Test
    fun `a wildcard media type for a file rejects the instance with 422 before the upload`() {
        whenever(multipartInstanceMapper.map(any(), any(), any())).thenAnswer { invocation ->
            invocation.getArgument<(MultipartFileReference) -> UUID>(2)(
                MultipartFileReference(partName = "document", type = MediaType.parseMediaType("application/*")),
            )
            instanceObject
        }
        val document = MockMultipartFile("document", "document.pdf", MediaType.APPLICATION_PDF_VALUE, ByteArray(1))

        val exception =
            assertThrows<ResponseStatusException> {
                multipartInstanceProcessor.processInstance(
                    Any(),
                    listOf(document),
                )
            }

        assertThat(exception.statusCode).isEqualTo(HttpStatus.UNPROCESSABLE_CONTENT)
        assertThat(exception.reason).startsWith("Invalid media type 'application/*'")
        verify(fileClient, never()).postFile(any<MultipartFileUpload>())
        verify(instanceErrorEventProducerService).publishInstanceRejectedErrorEvent(any(), any())
    }

    @Test
    fun `a wildcard Content-Type on the file part is uploaded as application octet-stream`() {
        whenever(fileClient.postFile(any<MultipartFileUpload>())).thenReturn(UUID.randomUUID())
        whenever(multipartInstanceMapper.map(any(), any(), any())).thenAnswer { invocation ->
            invocation.getArgument<(MultipartFileReference) -> UUID>(2)(MultipartFileReference(partName = "document"))
            instanceObject
        }
        val document = MockMultipartFile("document", "document.pdf", "application/*", ByteArray(1))

        multipartInstanceProcessor.processInstance(Any(), listOf(document))

        val upload = argumentCaptor<MultipartFileUpload>()
        verify(fileClient).postFile(upload.capture())
        assertThat(upload.firstValue.type).isEqualTo(MediaType.APPLICATION_OCTET_STREAM)
    }
}
