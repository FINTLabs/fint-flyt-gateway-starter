package no.novari.flyt.gateway.instance.error

import jakarta.servlet.http.HttpServletRequest

object ErrorResponseUtils {
    fun resolveFullUrl(request: HttpServletRequest): String {
        val forwardedProto = request.getHeader("X-Forwarded-Proto")
        val forwardedHost = request.getHeader("X-Forwarded-Host")
        val forwardedPort = request.getHeader("X-Forwarded-Port")

        val hasForwardedHeaders =
            forwardedProto != null || forwardedHost != null || forwardedPort != null

        if (!hasForwardedHeaders) {
            val base = request.requestURL.toString()
            return request.queryString
                ?.takeIf { it.isNotBlank() }
                ?.let { "$base?$it" }
                ?: base
        }

        val scheme = forwardedProto ?: request.scheme ?: "http"
        val host = forwardedHost ?: request.serverName
        val port =
            forwardedPort
                ?: request.serverPort
                    .takeIf { it > 0 }
                    ?.toString()

        return buildString {
            append(scheme)
            append("://")
            append(host)

            if (
                port != null &&
                !host.contains(":") &&
                port != "80" &&
                port != "443"
            ) {
                append(":")
                append(port)
            }

            append(request.requestURI)

            request.queryString
                ?.takeIf { it.isNotBlank() }
                ?.let {
                    append("?")
                    append(it)
                }
        }
    }
}
