package no.novari.flyt.gateway.instance.error

import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.web.bind.annotation.RestControllerAdvice

/** The default advice for every controller. A gateway's own advice extends [GatewayExceptionHandler] instead. */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
class GlobalExceptionHandler : GatewayExceptionHandler()
