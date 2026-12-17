package no.novari.flyt.gateway.instance

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.http.HttpStatus
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.body
import org.springframework.web.server.ResponseStatusException

/**
 * Client for the internal client API in fint-flyt-history-service.
 *
 * Returns `null` on 404. Another 4xx is a mistake in the call and is thrown as is (500). A failure on
 * history-service's side, or no response, is thrown as 502, so a gateway endpoint answers 502 without handling it.
 */
class HistoryClient(
    @param:Qualifier("historyRestClient")
    private val restClient: RestClient,
) {
    fun getArchiveInstanceId(
        sourceApplicationId: Long,
        sourceApplicationInstanceId: String,
    ): String? =
        try {
            restClient
                .get()
                .uri { builder ->
                    builder
                        .path("/archive-instance-id")
                        .queryParam("sourceApplicationId", sourceApplicationId)
                        .queryParam("sourceApplicationInstanceId", "{sourceApplicationInstanceId}")
                        .build(sourceApplicationInstanceId)
                }.retrieve()
                .body<String>()
        } catch (_: HttpClientErrorException.NotFound) {
            null
        } catch (ex: RestClientException) {
            if (ex is RestClientResponseException && ex.statusCode.is4xxClientError) throw ex
            log.warn("Could not look up archive instance id in history-service", ex)
            throw ResponseStatusException(HttpStatus.BAD_GATEWAY, BAD_GATEWAY_MESSAGE, ex)
        }

    private companion object {
        private const val BAD_GATEWAY_MESSAGE = "Kunne ikke slå opp saken i Flyt. Prøv igjen senere."
        private val log = LoggerFactory.getLogger(HistoryClient::class.java)
    }
}
