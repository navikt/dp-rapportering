package no.nav.dagpenger.rapportering.utils

import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import org.slf4j.MDC
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

// Samme nøkkel som naisApp/CallLogging bruker for callId i MDC. Brukes kun for logging.
const val KORRELASJON_ID_MDC_KEY = HttpHeaders.XRequestId

// DB har maks 54 tegn i korrelasjon_id-feltet, så vi kan ikke ha flere, ellers får vi SQL-feil
private const val KORRELASJON_ID_MAKS_LENGDE = 54

/**
 * korrelasjonId for gjeldende coroutine. Dette er kilden til sannhet for korrelasjonId i kall_logg.
 * Elementet følger coroutinen (også ved withContext(Dispatchers.IO)) og ligger aldri igjen på en tråd.
 */
class KorrelasjonId(
    val verdi: String,
) : AbstractCoroutineContextElement(KorrelasjonId) {
    companion object Key : CoroutineContext.Key<KorrelasjonId>
}

/**
 * Henter korrelasjonId for gjeldende kontekst (innkommende request eller [medKorrelasjonId]-blokk).
 * Finnes det ingen korrelasjonId i konteksten, genereres en ny for hvert kall.
 */
suspend fun getCallId(): String = currentCoroutineContext()[KorrelasjonId]?.verdi ?: generateCallId()

/**
 * Kjører [block] med [korrelasjonId], slik at alle kall_logg-rader (inn, ut, Kafka) som lagres i blokken
 * får samme korrelasjonId. Verdien legges også i MDC, men kun for at logglinjer skal inneholde den.
 */
suspend fun <T> medKorrelasjonId(
    korrelasjonId: String = generateCallId(),
    block: suspend CoroutineScope.() -> T,
): T {
    val id = korrelasjonId.takeIf { it.isNotBlank() }?.take(KORRELASJON_ID_MAKS_LENGDE) ?: generateCallId()
    val mdc = (MDC.getCopyOfContextMap() ?: emptyMap()) + (KORRELASJON_ID_MDC_KEY to id)

    return withContext(KorrelasjonId(id) + MDCContext(mdc), block)
}
