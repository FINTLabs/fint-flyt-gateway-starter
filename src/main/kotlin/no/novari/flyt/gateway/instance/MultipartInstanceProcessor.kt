package no.novari.flyt.gateway.instance

import no.novari.flyt.gateway.instance.exception.AbstractInstanceRejectedException
import no.novari.flyt.gateway.instance.exception.IntegrationDeactivatedException
import no.novari.flyt.gateway.instance.exception.MultipartFileReferenceException
import no.novari.flyt.gateway.instance.exception.MultipartFileUploadException
import no.novari.flyt.gateway.instance.exception.NoIntegrationException
import no.novari.flyt.gateway.instance.exception.rejectingInvalidMediaType
import no.novari.flyt.gateway.instance.kafka.InstanceErrorEventProducerService
import no.novari.flyt.gateway.instance.kafka.ReceivedInstanceEventProducerService
import no.novari.flyt.gateway.instance.model.Integration
import no.novari.flyt.gateway.instance.model.MultipartFileReference
import no.novari.flyt.gateway.instance.model.MultipartFileUpload
import no.novari.flyt.gateway.instance.model.SourceApplicationIdAndSourceApplicationIntegrationId
import no.novari.flyt.gateway.instance.validation.InstanceValidationException
import no.novari.flyt.gateway.instance.validation.InstanceValidationService
import no.novari.flyt.kafka.instanceflow.headers.InstanceFlowHeaders
import no.novari.flyt.security.FlytSecurityProperties
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

class MultipartInstanceProcessor<T : Any>(
    private val intgrConfClient: IntgrConfClient,
    private val instanceValidationService: InstanceValidationService,
    private val receivedInstanceEventProducerService: ReceivedInstanceEventProducerService,
    private val instanceErrorEventProducerService: InstanceErrorEventProducerService,
    private val flytSecurityProperties: FlytSecurityProperties,
    private val fileClient: FileClient,
    private val sourceApplicationIntegrationIdFunction: (T) -> String,
    private val sourceApplicationInstanceIdFunction: (T) -> String,
    private val multipartInstanceMapper: MultipartInstanceMapper<T>,
) {
    @Value("\${novari.flyt.gateway-starter.check-integration-exists:true}")
    var checkIntegrationExists: Boolean = true

    /** Processes an instance from the gateway's source application, see `novari.flyt.security.external`. */
    fun processInstance(
        incomingInstance: T,
        multipartFiles: Collection<MultipartFile>,
    ): ResponseEntity<Void> =
        processInstance(flytSecurityProperties.configuredSourceApplicationId(), incomingInstance, multipartFiles)

    fun processInstance(
        sourceApplicationId: Long,
        incomingInstance: T,
        multipartFiles: Collection<MultipartFile>,
    ): ResponseEntity<Void> {
        val fileIds = mutableListOf<UUID>()
        var headers =
            InstanceFlowHeaders(
                sourceApplicationId = sourceApplicationId,
                correlationId = UUID.randomUUID(),
                fileIds = fileIds,
            )
        val sourceApplicationInstanceId: String

        try {
            val sourceApplicationIntegrationId = sourceApplicationIntegrationIdFunction(incomingInstance)
            sourceApplicationInstanceId = sourceApplicationInstanceIdFunction(incomingInstance)

            headers =
                headers.copy(
                    sourceApplicationIntegrationId = sourceApplicationIntegrationId,
                    sourceApplicationInstanceId = sourceApplicationInstanceId,
                )

            instanceValidationService.validate(incomingInstance)?.let {
                throw InstanceValidationException(it)
            }

            require(sourceApplicationIntegrationId.isNotBlank()) {
                "sourceApplicationIntegrationId is blank, and was not caught in validation"
            }
            require(sourceApplicationInstanceId.isNotBlank()) {
                "sourceApplicationInstanceId is blank, and was not caught in validation"
            }

            val idPair =
                SourceApplicationIdAndSourceApplicationIntegrationId(
                    sourceApplicationId = sourceApplicationId,
                    sourceApplicationIntegrationId = sourceApplicationIntegrationId,
                )

            if (checkIntegrationExists) {
                val integration =
                    intgrConfClient
                        .getIntegration(idPair)
                        ?: throw NoIntegrationException(idPair)
                headers = headers.copy(integrationId = integration.id)
                if (integration.state == Integration.State.DEACTIVATED) {
                    throw IntegrationDeactivatedException(integration)
                }
            }
        } catch (e: InstanceValidationException) {
            publishErrorEvent(log) { instanceErrorEventProducerService.publishInstanceValidationErrorEvent(headers, e) }
            throw ResponseStatusException(
                HttpStatus.UNPROCESSABLE_CONTENT,
                buildString {
                    append("Validation error: ")
                    append(e.validationErrors.joinToString { "'${it.fieldPath} ${it.errorMessage}'" })
                },
            )
        } catch (e: NoIntegrationException) {
            publishErrorEvent(log) { instanceErrorEventProducerService.publishNoIntegrationFoundErrorEvent(headers, e) }
            throw ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, e.message)
        } catch (e: IntegrationDeactivatedException) {
            publishErrorEvent(log) {
                instanceErrorEventProducerService.publishIntegrationDeactivatedErrorEvent(headers, e)
            }
            throw ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, e.message)
        } catch (e: RuntimeException) {
            publishErrorEvent(log) { instanceErrorEventProducerService.publishGeneralSystemErrorEvent(headers) }
            throw e
        }

        return try {
            val multipartFileParts = MultipartFileParts(multipartFiles)
            val instanceObject =
                rejectingInvalidMediaType {
                    multipartInstanceMapper.map(
                        sourceApplicationId,
                        incomingInstance,
                    ) { fileReference ->
                        val multipartFile = multipartFileParts.resolve(fileReference)
                        val fileUpload =
                            fileReference.toMultipartFileUpload(
                                sourceApplicationId = sourceApplicationId,
                                sourceApplicationInstanceId = sourceApplicationInstanceId,
                                multipartFile = multipartFile,
                            )
                        fileClient
                            .postFile(fileUpload)
                            .also(fileIds::add)
                    }
                }
            receivedInstanceEventProducerService.publish(headers, instanceObject)
            ResponseEntity.accepted().build()
        } catch (e: AbstractInstanceRejectedException) {
            log.error("Instance receival error", e)
            publishErrorEvent(log) { instanceErrorEventProducerService.publishInstanceRejectedErrorEvent(headers, e) }
            throw ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, e.message, e)
        } catch (e: MultipartFileUploadException) {
            log.error("File upload error", e)
            publishErrorEvent(log) {
                instanceErrorEventProducerService.publishMultipartFileUploadErrorEvent(headers, e)
            }
            throw ResponseStatusException(e.gatewayStatus, e.message, e)
        } catch (e: Exception) {
            log.error("General system error", e)
            publishErrorEvent(log) { instanceErrorEventProducerService.publishGeneralSystemErrorEvent(headers) }
            throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "General system error", e)
        }
    }

    private fun MultipartFileReference.toMultipartFileUpload(
        sourceApplicationId: Long,
        sourceApplicationInstanceId: String,
        multipartFile: MultipartFile,
    ): MultipartFileUpload =
        MultipartFileUpload(
            name = fileName ?: multipartFile.originalFilename?.takeIf { it.isNotBlank() } ?: partName,
            sourceApplicationId = sourceApplicationId,
            sourceApplicationInstanceId = sourceApplicationInstanceId,
            type = type?.requireConcrete() ?: multipartFile.contentType.toMediaTypeOrDefault(),
            encoding = encoding,
            multipartFile = multipartFile,
        )

    // The file part is uploaded with its media type as Content-Type, and Spring refuses a wildcard there.
    private fun MediaType.requireConcrete(): MediaType =
        takeIf { it.isConcrete }
            ?: throw MultipartFileReferenceException(
                "Invalid media type '$this'. A file needs a concrete media type, such as application/pdf.",
            )

    private fun String?.toMediaTypeOrDefault(): MediaType =
        this
            ?.takeIf { it.isNotBlank() }
            ?.let { contentType ->
                runCatching { MediaType.parseMediaType(contentType) }.getOrNull()
            }?.takeIf { it.isConcrete }
            ?: MediaType.APPLICATION_OCTET_STREAM

    companion object {
        private val log: Logger = LoggerFactory.getLogger(this::class.java)
    }
}
