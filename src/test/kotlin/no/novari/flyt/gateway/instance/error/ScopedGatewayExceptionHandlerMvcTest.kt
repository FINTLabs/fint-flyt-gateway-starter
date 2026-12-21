package no.novari.flyt.gateway.instance.error

import org.junit.jupiter.api.Test
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.mock.http.MockHttpInputMessage
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.client.RestClientException
import org.springframework.web.context.request.WebRequest
import org.springframework.web.server.ResponseStatusException

/** A gateway's own advice extends [GatewayExceptionHandler], so an upstream 502 is not taken for a bad request. */
class ScopedGatewayExceptionHandlerMvcTest {
    private val mvc =
        MockMvcBuilders
            .standaloneSetup(ScopedController(), OtherController())
            .setControllerAdvice(ScopedAdvice(), GlobalExceptionHandler())
            .build()

    @Test
    fun `the scoped advice answers an unreadable request body with its own 400`() {
        mvc
            .perform(post("/scoped").contentType(MediaType.APPLICATION_JSON).content("{"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value(SCOPED_MESSAGE))
    }

    @Test
    fun `an upstream 502 whose cause is an unreadable response body stays 502`() {
        mvc
            .perform(get("/scoped/upstream"))
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.status").value(502))
            .andExpect(jsonPath("$.message").value("Flyt could not store the document."))
    }

    @Test
    fun `other controllers keep the default advice`() {
        mvc
            .perform(post("/other").contentType(MediaType.APPLICATION_JSON).content("{"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value("Ugyldig forespørsel. Mangler påkrevde felter eller ugyldig JSON."))
    }

    @RestController
    class ScopedController {
        @PostMapping("/scoped")
        fun post(
            @RequestBody body: Map<String, String>,
        ) = body

        @GetMapping("/scoped/upstream")
        fun upstream(): Nothing =
            throw ResponseStatusException(
                HttpStatus.BAD_GATEWAY,
                "Flyt could not store the document.",
                RestClientException(
                    "Error while extracting response for type [UUID]",
                    HttpMessageNotReadableException("Not a UUID", MockHttpInputMessage(ByteArray(0))),
                ),
            )
    }

    @RestController
    class OtherController {
        @PostMapping("/other")
        fun post(
            @RequestBody body: Map<String, String>,
        ) = body
    }

    @RestControllerAdvice(assignableTypes = [ScopedController::class])
    @Order(Ordered.HIGHEST_PRECEDENCE)
    class ScopedAdvice : GatewayExceptionHandler() {
        override fun handleHttpMessageNotReadable(
            ex: HttpMessageNotReadableException,
            headers: HttpHeaders,
            status: HttpStatusCode,
            request: WebRequest,
        ): ResponseEntity<Any> = buildError(HttpStatus.BAD_REQUEST, SCOPED_MESSAGE, "/scoped")
    }

    private companion object {
        const val SCOPED_MESSAGE = "Scoped advice"
    }
}
