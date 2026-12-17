package no.nav.dagpenger.rapportering.jobs

import io.kotest.matchers.shouldBe
import io.ktor.http.HttpStatusCode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import no.nav.dagpenger.rapportering.api.ApiTestSetup.Companion.setEnvConfig
import no.nav.dagpenger.rapportering.api.rapporteringsperiodeFor
import no.nav.dagpenger.rapportering.connector.createMockClient
import no.nav.dagpenger.rapportering.metrics.JobbkjøringMetrikker
import no.nav.dagpenger.rapportering.repository.BekreftelsesmeldingRepository
import no.nav.dagpenger.rapportering.repository.RapporteringRepository
import no.nav.dagpenger.rapportering.service.ArbeidssøkerService
import no.nav.dagpenger.rapportering.utils.UUIDv7
import no.nav.dagpenger.rapportering.utils.getCallId
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.Collections

class SendBekreftelsesmeldingerJobTest {
    private val jobbkjøringMetrikker = mockk<JobbkjøringMetrikker>(relaxed = true)

    companion object {
        @BeforeAll
        @JvmStatic
        fun setup() {
            setEnvConfig()
        }
    }

    @Test
    fun `start sender bekreftelsesmelding og inkrementerer metrikker`() {
        val ident = "01020312345"

        val uuid1 = UUIDv7.newUuid()
        val rapporteringsperiodeId1 = UUIDv7.newUuid().toString()
        val uuid2 = UUIDv7.newUuid()
        val rapporteringsperiodeId2 = UUIDv7.newUuid().toString()

        val fom = LocalDate.now().minusDays(13)
        val tom = LocalDate.now()
        val rapporteringsperiode2 =
            rapporteringsperiodeFor(
                id = rapporteringsperiodeId2,
                fraOgMed = fom,
                tilOgMed = tom,
                registrertArbeidssoker = true,
            )
        val oppdatertRapporteringsperiode2 = rapporteringsperiode2.copy(registrertArbeidssoker = false)

        val sendtBekreftelseId = UUIDv7.newUuid()

        val bekreftelsesmeldingRepository = mockk<BekreftelsesmeldingRepository>()
        coEvery {
            bekreftelsesmeldingRepository.hentBekreftelsesmeldingerSomSkalSendes(eq(LocalDate.now()))
        } returns
            listOf(
                Triple(uuid1, rapporteringsperiodeId1, ident),
                Triple(uuid2, rapporteringsperiodeId2, ident),
            )
        coEvery {
            bekreftelsesmeldingRepository.oppdaterBekreftelsesmelding(
                eq(uuid2),
                eq(sendtBekreftelseId),
                any(),
            )
        } returns Unit

        // rapporteringsperiodeId1 eksisterer ikke
        // rapporteringsperiodeId2 eksisterer
        // Ikke-eksisterende perioder skal ikke forhindre at eksisterende perioder sendes
        val rapporteringRepository = mockk<RapporteringRepository>()
        coEvery {
            rapporteringRepository.hentRapporteringsperiode(
                eq(rapporteringsperiodeId1),
                eq(ident),
            )
        } returns null
        coEvery {
            rapporteringRepository.hentRapporteringsperiode(
                eq(rapporteringsperiodeId2),
                eq(ident),
            )
        } returns rapporteringsperiode2

        val arbeidssøkerService = mockk<ArbeidssøkerService>()
        coEvery { arbeidssøkerService.sendBekreftelse(eq(ident), eq(oppdatertRapporteringsperiode2)) } returns sendtBekreftelseId

        val sendBekreftelsesmeldingerJob =
            SendBekreftelsesmeldingerJob(
                httpClient = createMockClient(HttpStatusCode.InternalServerError, ""),
                bekreftelsesmeldingRepository = bekreftelsesmeldingRepository,
                rapporteringRepository = rapporteringRepository,
                arbeidssøkerService = arbeidssøkerService,
                jobbkjøringMetrikker = jobbkjøringMetrikker,
            )

        sendBekreftelsesmeldingerJob.start(0)

        verify(exactly = 1, timeout = 1000) { jobbkjøringMetrikker.jobbSjekketOmDenSkulleKjøre() }
        verify(exactly = 1) { jobbkjøringMetrikker.jobbFullfort(duration = any(), affectedRows = 2) }
        verify(exactly = 0) { jobbkjøringMetrikker.jobbFeilet() }

        // sendBekreftelse og oppdaterBekreftelsesmelding må kalles for rapporteringsperiodeId2
        coVerify(exactly = 1) {
            arbeidssøkerService.sendBekreftelse(
                eq(ident),
                eq(oppdatertRapporteringsperiode2),
            )
            bekreftelsesmeldingRepository.oppdaterBekreftelsesmelding(
                eq(uuid2),
                eq(sendtBekreftelseId),
                any(),
            )
        }
    }

    @Test
    fun `hver bekreftelsesmelding får egen korrelasjonId`() {
        val ident = "01020312345"
        val meldinger = List(3) { Triple(UUIDv7.newUuid(), UUIDv7.newUuid().toString(), ident) }

        val bekreftelsesmeldingRepository = mockk<BekreftelsesmeldingRepository>()
        coEvery { bekreftelsesmeldingRepository.hentBekreftelsesmeldingerSomSkalSendes(any()) } returns meldinger
        coEvery { bekreftelsesmeldingRepository.oppdaterBekreftelsesmelding(any(), any(), any()) } returns Unit

        val rapporteringRepository = mockk<RapporteringRepository>()
        meldinger.forEach { (_, rapporteringId, _) ->
            coEvery { rapporteringRepository.hentRapporteringsperiode(eq(rapporteringId), eq(ident)) } returns
                rapporteringsperiodeFor(id = rapporteringId, registrertArbeidssoker = true)
        }

        // korrelasjonId slik den ser ut for hver kall_logg-rad (REST og Kafka) som lagres for en bekreftelsesmelding
        val korrelasjonIderPerMelding = Collections.synchronizedList(mutableListOf<List<String>>())
        val arbeidssøkerService = mockk<ArbeidssøkerService>()
        coEvery { arbeidssøkerService.sendBekreftelse(any(), any()) } coAnswers {
            val første = getCallId()
            withContext(Dispatchers.IO) {
                korrelasjonIderPerMelding.add(listOf(første, getCallId()))
            }
            UUIDv7.newUuid()
        }

        SendBekreftelsesmeldingerJob(
            httpClient = createMockClient(HttpStatusCode.InternalServerError, ""),
            bekreftelsesmeldingRepository = bekreftelsesmeldingRepository,
            rapporteringRepository = rapporteringRepository,
            arbeidssøkerService = arbeidssøkerService,
            jobbkjøringMetrikker = jobbkjøringMetrikker,
        ).start(0)

        verify(exactly = 1, timeout = 1000) { jobbkjøringMetrikker.jobbFullfort(duration = any(), affectedRows = 3) }

        korrelasjonIderPerMelding.size shouldBe 3
        korrelasjonIderPerMelding.forEach { it.toSet().size shouldBe 1 }
        korrelasjonIderPerMelding.map { it.first() }.toSet().size shouldBe 3
    }

    @Test
    fun `start inkrementerer metrikker hvis jobben feiler`() {
        val bekreftelsesmeldingRepository = mockk<BekreftelsesmeldingRepository>()
        coEvery { bekreftelsesmeldingRepository.hentBekreftelsesmeldingerSomSkalSendes(any()) } throws RuntimeException()

        val sendBekreftelsesmeldingerJob =
            SendBekreftelsesmeldingerJob(
                httpClient = createMockClient(HttpStatusCode.InternalServerError, ""),
                bekreftelsesmeldingRepository = bekreftelsesmeldingRepository,
                rapporteringRepository = mockk<RapporteringRepository>(),
                arbeidssøkerService = mockk<ArbeidssøkerService>(),
                jobbkjøringMetrikker = jobbkjøringMetrikker,
            )

        sendBekreftelsesmeldingerJob.start(0)

        verify(exactly = 1, timeout = 1000) { jobbkjøringMetrikker.jobbSjekketOmDenSkulleKjøre() }
        verify(exactly = 0) { jobbkjøringMetrikker.jobbFullfort(duration = any(), affectedRows = any()) }
        verify(exactly = 1) { jobbkjøringMetrikker.jobbFeilet() }
    }
}
