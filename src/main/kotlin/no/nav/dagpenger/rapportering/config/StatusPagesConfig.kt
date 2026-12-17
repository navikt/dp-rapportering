package no.nav.dagpenger.rapportering.config

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.plugins.ResponseException
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.JsonConvertException
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.NotFoundException
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import no.nav.dagpenger.rapportering.api.HttpProblem
import no.nav.dagpenger.rapportering.exceptions.RapporteringsperiodeNotFoundException
import no.nav.dagpenger.rapportering.metrics.MeldepliktMetrikker
import no.nav.dagpenger.rapportering.utils.korrelasjonId
import java.net.URI

private val logger = KotlinLogging.logger {}

internal fun StatusPagesConfig.statusPagesConfig(meldepliktMetrikker: MeldepliktMetrikker) {
    exception<Throwable> { call, cause ->
        when (cause) {
            is ResponseException -> {
                logger.error(cause) { "Feil ved uthenting av rapporteringsperiode" }
                meldepliktMetrikker.rapporteringApiFeil.increment()

                call.respond(
                    cause.response.status,
                    HttpProblem(
                        type = URI("urn:connector:rapporteringsperiode"),
                        title = "Feil ved uthenting av rapporteringsperiode",
                        detail = cause.message,
                        status = cause.response.status.value,
                        instance = URI(call.request.uri),
                        correlationId = call.korrelasjonId,
                    ),
                )
            }

            is JsonConvertException -> {
                logger.error(cause) { "Feil ved mapping av rapporteringsperiode" }
                meldepliktMetrikker.rapporteringApiFeil.increment()

                call.respond(
                    HttpStatusCode.InternalServerError,
                    HttpProblem(title = "Feilet", detail = cause.message, correlationId = call.korrelasjonId),
                )
            }

            is IllegalArgumentException -> {
                logger.error(cause) { "Kunne ikke håndtere API kall - Bad request" }
                meldepliktMetrikker.rapporteringApiFeil.increment()

                call.respond(
                    HttpStatusCode.BadRequest,
                    HttpProblem(title = "Feilet", detail = cause.message, status = 400, correlationId = call.korrelasjonId),
                )
            }

            is NotFoundException -> {
                logger.error(cause) { "Kunne ikke håndtere API kall - Ikke funnet" }
                meldepliktMetrikker.rapporteringApiFeil.increment()

                call.respond(
                    HttpStatusCode.NotFound,
                    HttpProblem(title = "Feilet", detail = cause.message, status = 404, correlationId = call.korrelasjonId),
                )
            }

            is RapporteringsperiodeNotFoundException -> {
                logger.warn(cause) { "Kunne ikke håndtere API kall - Rapporteringsperiode ikke funnet" }
                meldepliktMetrikker.rapporteringApiFeil.increment()

                call.respond(
                    HttpStatusCode.NotFound,
                    HttpProblem(title = "Ikke funnet", detail = cause.message, status = 404, correlationId = call.korrelasjonId),
                )
            }

            is BadRequestException -> {
                logger.error(cause) { "Kunne ikke håndtere API kall - Feil i request" }
                meldepliktMetrikker.rapporteringApiFeil.increment()

                call.respond(
                    HttpStatusCode.BadRequest,
                    HttpProblem(title = "Feilet", detail = cause.message, status = 400, correlationId = call.korrelasjonId),
                )
            }

            else -> {
                logger.error(cause) { "Kunne ikke håndtere API kall" }
                meldepliktMetrikker.rapporteringApiFeil.increment()

                call.respond(
                    HttpStatusCode.InternalServerError,
                    HttpProblem(title = "Feilet", detail = cause.message, correlationId = call.korrelasjonId),
                )
            }
        }
    }
}
