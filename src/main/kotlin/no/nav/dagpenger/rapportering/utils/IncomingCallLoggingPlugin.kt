package no.nav.dagpenger.rapportering.utils

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpHeaders
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationPlugin
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseBodyReadyForSend
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.request.host
import io.ktor.server.request.httpMethod
import io.ktor.server.request.httpVersion
import io.ktor.server.request.path
import io.ktor.server.request.port
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
import io.ktor.util.AttributeKey
import io.ktor.utils.io.streams.asByteWriteChannel
import no.nav.dagpenger.rapportering.config.Configuration.NO_LOG_PATHS
import no.nav.dagpenger.rapportering.model.KallLogg
import no.nav.dagpenger.rapportering.repository.KallLoggRepository
import org.slf4j.MDC
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDateTime

val IncomingCallLoggingPlugin: ApplicationPlugin<ICDLPConfig> =
    createApplicationPlugin("IncomingCallLoggingPlugin", ::ICDLPConfig) {

        val logger = KotlinLogging.logger {}

        val kallLoggRepository = pluginConfig.kallLoggRepository
        val kallLoggIdAttr = AttributeKey<Long>("kallLoggId")
        var body = ""

        onCall { call ->
            if (NO_LOG_PATHS.firstOrNull { call.request.path().startsWith(it) } != null) {
                return@onCall
            }

            val ident = getIdent(call.request.headers)

            val requestData =
                StringBuilder()
                    .apply {
                        val request = call.request

                        appendLine("${request.httpMethod.value} ${request.host()}:${request.port()}${request.uri} ${request.httpVersion}")

                        request.headers.forEach { header, values ->
                            if (header.equals(HttpHeaders.Authorization, ignoreCase = true)) {
                                appendLine("$header: <hidden>")
                            } else {
                                appendLine("$header: ${headersToString(values)}")
                            }
                        }

                        // empty line before body as in HTTP request
                        appendLine()

                        // body
                        appendLine(call.receiveText())
                    }.toString()

            try {
                val kallLoggId =
                    kallLoggRepository.lagreKallLogg(
                        KallLogg(
                            korrelasjonId = getCallId(),
                            tidspunkt = LocalDateTime.now(),
                            type = "REST",
                            kallRetning = "INN",
                            method = call.request.httpMethod.value,
                            operation = call.request.path(),
                            status = 0,
                            kallTid = Instant.now().toEpochMilli(),
                            request = requestData,
                            response = "",
                            ident = ident,
                            logginfo = "",
                        ),
                    )
                call.attributes.put(kallLoggIdAttr, kallLoggId)
            } catch (e: Exception) {
                logger.error(e) { "Kunne ikke lagre kall logg" }
            }
        }

        on(ResponseBodyReadyForSend) { call, content ->
            if (NO_LOG_PATHS.firstOrNull { call.request.path().startsWith(it) } != null) {
                return@on
            }

            body = readBody(content)
        }

        on(ResponseSent) { call ->
            if (NO_LOG_PATHS.firstOrNull { call.request.path().startsWith(it) } != null) {
                return@on
            }

            val kallLoggId = call.attributes[kallLoggIdAttr]

            val responseData =
                StringBuilder()
                    .apply {
                        val response = call.response

                        appendLine("${response.status()?.value} ${response.status()?.description}")

                        response.headers.allValues().forEach { header, values ->
                            if (header.equals(HttpHeaders.Authorization, ignoreCase = true)) {
                                appendLine("$header: <hidden>")
                            } else {
                                appendLine("$header: ${headersToString(values)}")
                            }
                        }

                        // empty line before body as in HTTP response
                        appendLine()

                        // body
                        appendLine(body)
                    }.toString()

            kallLoggRepository.lagreResponse(kallLoggId, call.response.status()?.value ?: 0, responseData)
        }
    }

class ICDLPConfig {
    lateinit var kallLoggRepository: KallLoggRepository
}

fun getCallId(): String {
    var korrelasjonId = MDC.get(HttpHeaders.XRequestId)

    if (korrelasjonId == null || korrelasjonId.isBlank()) {
        korrelasjonId = generateCallId()
        MDC.put(HttpHeaders.XRequestId, korrelasjonId)
    }

    // DB has max 54 signs in the korrelasjon_id field, so we must not have more otherwise we will get SQL error
    if (korrelasjonId.length > 54) {
        korrelasjonId = korrelasjonId.substring(0, 54)
    }

    return korrelasjonId
}

private suspend fun readBody(content: Any): String {
    var bytes = ByteArray(0)

    if (content is OutgoingContent.ByteArrayContent) {
        bytes = content.bytes()
    } else if (content is OutgoingContent.WriteChannelContent) {
        val stream = ByteArrayOutputStream()
        val channel = stream.asByteWriteChannel()
        content.writeTo(channel)
        channel.flushAndClose()
        bytes = stream.toByteArray()
    }

    return bytes.toString(Charsets.UTF_8)
}
