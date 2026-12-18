package no.nav.dagpenger.rapportering.service

import com.github.navikt.tbd_libs.rapids_and_rivers_api.RapidsConnection
import de.redsix.pdfcompare.CompareResultImpl
import de.redsix.pdfcompare.PageArea
import de.redsix.pdfcompare.PdfComparator
import io.kotest.matchers.equals.shouldBeEqual
import io.kotest.matchers.shouldBe
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.util.toMap
import io.ktor.utils.io.ByteReadChannel
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.slot
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import no.nav.dagpenger.rapportering.ApplicationBuilder
import no.nav.dagpenger.rapportering.ApplicationBuilder.Companion.getRapidsConnection
import no.nav.dagpenger.rapportering.api.ApiTestSetup.Companion.setEnvConfig
import no.nav.dagpenger.rapportering.config.Configuration
import no.nav.dagpenger.rapportering.config.Configuration.defaultObjectMapper
import no.nav.dagpenger.rapportering.config.Configuration.journalføringBehov
import no.nav.dagpenger.rapportering.connector.AnsvarligSystem
import no.nav.dagpenger.rapportering.connector.createHttpClient
import no.nav.dagpenger.rapportering.model.Aktivitet
import no.nav.dagpenger.rapportering.model.Dag
import no.nav.dagpenger.rapportering.model.KortType
import no.nav.dagpenger.rapportering.model.MidlertidigLagretData
import no.nav.dagpenger.rapportering.model.OpprettetAv
import no.nav.dagpenger.rapportering.model.Periode
import no.nav.dagpenger.rapportering.model.Rapporteringsperiode
import no.nav.dagpenger.rapportering.model.RapporteringsperiodeStatus.TilUtfylling
import no.nav.dagpenger.rapportering.repository.JournalfoeringRepository
import no.nav.dagpenger.rapportering.repository.KallLoggRepository
import no.nav.dagpenger.rapportering.repository.Postgres.database
import no.nav.dagpenger.rapportering.utils.OutgoingCallLoggingPlugin
import no.nav.dagpenger.rapportering.utils.UUIDv7
import no.nav.dagpenger.rapportering.utils.getCallId
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Base64

class JournalfoeringServiceTest {
    private val ident = "01020312345"
    private val navn = "Test Testesen"
    private val userAgent = "Some agent"
    private val frontendGithubSha = "frontendabcdwfg"
    private val backendGithubSha = "backendabcdwfg"
    private val loginLevel = 4
    private val headers =
        Headers.build {
            append("useragent", userAgent)
            append("githubsha", frontendGithubSha)
        }

    private val objectMapper =
        JsonMapper
            .builder()
            .addModule(
                KotlinModule
                    .Builder()
                    .build(),
            ).configure(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS, false)
            .build()

    companion object {
        private const val PDF_GENERATOR_TOKEN = "pdfGeneratorToken"

        @BeforeAll
        @JvmStatic
        fun setup() {
            setEnvConfig()

            mockkObject(Configuration)
            every { Configuration.pdfGeneratorTokenProvider } returns { PDF_GENERATOR_TOKEN }
        }

        @AfterAll
        @JvmStatic
        fun cleanup() {
            unmockkObject(Configuration)
        }
    }

    @Test
    fun `Kan opprette og sende journalpost`() {
        test()
    }

    @Test
    fun `Kan opprette og sende journalpost ved endring`() {
        test(true)
    }

    @Test
    fun `Kan opprette og sende journalpost med AnsvarligSystem = DP`() {
        test(false, AnsvarligSystem.DP)
    }

    @Test
    fun `Kan lagre data midlertidig ved feil ved generering av PDF`() {
        setProperties()

        // Oppretter rapporteringsperiode
        val rapporteringsperiode = createRapporteringsperiode(false)

        // Mock svar fra PDFgenerator
        val mockPdfGeneratorEngine =
            MockEngine { _ ->
                respond(
                    content = ByteReadChannel.Empty,
                    status = HttpStatusCode.BadGateway,
                    headers = headersOf(HttpHeaders.ContentType, "application/pdf"),
                )
            }

        // Mock
        val journalfoeringRepository = mockk<JournalfoeringRepository>()
        coEvery { journalfoeringRepository.lagreDataMidlertidig(any()) } just runs

        val kallLoggService = mockk<KallLoggService>()

        val pdlService = mockk<PdlService>()
        coEvery { pdlService.hentNavn(any()) } returns navn

        val journalfoeringService =
            JournalfoeringService(
                journalfoeringRepository,
                kallLoggService,
                pdlService,
                createHttpClient(mockPdfGeneratorEngine),
            )

        // Prøver å journalføre
        runBlocking {
            journalfoeringService.journalfoer(
                ident,
                loginLevel,
                headers,
                rapporteringsperiode,
                AnsvarligSystem.ARENA,
            )
        }

        checkPdfGeneratorRequest(mockPdfGeneratorEngine)

        // Får feil og sjekker at JournalfoeringService lagrer data midlertidig
        val rapporteringsperiodeJson = defaultObjectMapper.writeValueAsString(rapporteringsperiode)
        coVerify(exactly = 1) {
            journalfoeringRepository.lagreDataMidlertidig(
                eq(
                    MidlertidigLagretData(
                        ident,
                        navn,
                        loginLevel,
                        headers.toMap(),
                        rapporteringsperiodeJson,
                        AnsvarligSystem.ARENA,
                    ),
                ),
            )
        }
    }

    @Test
    fun `Kan lagre data midlertidig ved feil og sende paa nytt`() {
        setProperties()

        // Oppretter rapporteringsperiode
        val rapporteringsperiode = createRapporteringsperiode(false)

        // Mock svar fra PDFgenerator
        val pdf = this::class.java.getResource("/expected.pdf")!!.readBytes()
        val mockPdfGeneratorEngine =
            MockEngine { _ ->
                respond(
                    content = ByteReadChannel(pdf),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/pdf"),
                )
            }

        // Mock
        val journalfoeringRepository = mockk<JournalfoeringRepository>()
        coEvery { journalfoeringRepository.lagreDataMidlertidig(any()) } just runs
        coEvery { journalfoeringRepository.oppdaterMidlertidigLagretData(any(), any()) } just runs
        coEvery { journalfoeringRepository.sletteMidlertidigLagretData(any()) } just runs
        coEvery { journalfoeringRepository.hentMidlertidigLagretData() } returns
            listOf(
                Triple(
                    "1",
                    MidlertidigLagretData(
                        ident,
                        navn,
                        loginLevel,
                        headers.toMap(),
                        defaultObjectMapper.writeValueAsString(rapporteringsperiode),
                        AnsvarligSystem.DP,
                    ),
                    0,
                ),
            )

        val kallLoggService = mockk<KallLoggService>()
        coEvery { kallLoggService.lagreKafkaUtKallLogg(any()) } returns 1
        every { kallLoggService.lagreResponse(any(), any(), any()) } just runs
        every { kallLoggService.lagreRequest(any(), any()) } just runs

        val pdlService = mockk<PdlService>()
        coEvery { pdlService.hentNavn(any()) } returns navn

        val journalfoeringService =
            JournalfoeringService(
                journalfoeringRepository,
                kallLoggService,
                pdlService,
                createHttpClient(mockPdfGeneratorEngine),
            )

        val failingRapidsConnection = mockk<RapidsConnection>()
        every { failingRapidsConnection.publish(any(), any()) } throws RuntimeException("Kafka utilgjengelig")

        // Prøver å journalføre
        runBlocking {
            mockkObject(ApplicationBuilder) {
                every { getRapidsConnection() } returns failingRapidsConnection
                journalfoeringService.journalfoer(
                    ident,
                    loginLevel,
                    headers,
                    rapporteringsperiode,
                    AnsvarligSystem.DP,
                )
            }
        }

        // Får feil og sjekker at JournalfoeringService lagrer data midlertidig
        val rapporteringsperiodeJson = defaultObjectMapper.writeValueAsString(rapporteringsperiode)
        coVerify(exactly = 1) {
            journalfoeringRepository.lagreDataMidlertidig(
                eq(
                    MidlertidigLagretData(
                        ident,
                        navn,
                        loginLevel,
                        headers.toMap(),
                        rapporteringsperiodeJson,
                        AnsvarligSystem.DP,
                    ),
                ),
            )
        }

        runBlocking {
            journalfoeringService.journalfoerPaaNytt()
        }

        // Sjekker at JournalfoeringService prøvde å sende journalpost på nytt, fikk feil og oppdaterte retries
        coVerify(exactly = 1) { journalfoeringRepository.hentMidlertidigLagretData() }
        coVerify(exactly = 1) { journalfoeringRepository.oppdaterMidlertidigLagretData("1", 1) }

        // Oppretter mock for rapidsConnection slik at vi kan "sende" melding
        val message = slot<String>()
        val rapidsConnection = mockk<RapidsConnection>()
        justRun { rapidsConnection.publish(eq(ident), capture(message)) }

        runBlocking {
            mockkObject(ApplicationBuilder) {
                every { getRapidsConnection() } returns rapidsConnection

                // Kjør
                journalfoeringService.journalfoerPaaNytt()
            }
        }

        // Sjekk
        coVerify(exactly = 1) { journalfoeringRepository.sletteMidlertidigLagretData("1") }
        checkMessage(false, message.captured, rapporteringsperiode)
    }

    @Test
    fun `hver journalpost får egen korrelasjonId ved ny journalføring`() {
        System.setProperty("GITHUB_SHA", backendGithubSha)
        val rapporteringsperiode = createRapporteringsperiode(false)
        val lagretData =
            MidlertidigLagretData(
                ident,
                navn,
                loginLevel,
                headers.toMap(),
                defaultObjectMapper.writeValueAsString(rapporteringsperiode),
                AnsvarligSystem.DP,
            )
        val journalfoeringRepository = mockk<JournalfoeringRepository>()
        coEvery { journalfoeringRepository.hentMidlertidigLagretData() } returns
            listOf(Triple("1", lagretData, 0), Triple("2", lagretData, 0))
        coEvery { journalfoeringRepository.sletteMidlertidigLagretData(any()) } just runs

        val restIder = mutableListOf<String>()
        val kallLoggRepository = mockk<KallLoggRepository>()
        every { kallLoggRepository.lagreKallLogg(any()) } answers {
            restIder.add(firstArg<no.nav.dagpenger.rapportering.model.KallLogg>().korrelasjonId)
            1L
        }
        val kafkaIder = mutableListOf<String>()
        val kallLoggService = mockk<KallLoggService>()
        coEvery { kallLoggService.lagreKafkaUtKallLogg(any()) } coAnswers {
            kafkaIder.add(getCallId())
            1L
        }
        every { kallLoggService.lagreRequest(any(), any()) } just runs
        val rapidsConnection = mockk<RapidsConnection>()
        justRun { rapidsConnection.publish(any(), any()) }
        val engine =
            MockEngine { _ ->
                respond(ByteReadChannel.Empty, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/pdf"))
            }
        val client = HttpClient(engine)
        OutgoingCallLoggingPlugin(kallLoggRepository).intercept(client)
        val service = JournalfoeringService(journalfoeringRepository, kallLoggService, mockk(), client)

        runBlocking {
            mockkObject(ApplicationBuilder) {
                every { getRapidsConnection() } returns rapidsConnection
                service.journalfoerPaaNytt() shouldBe 2
            }
        }

        restIder.size shouldBe 2
        kafkaIder shouldBe restIder
        restIder.toSet().size shouldBe 2
        coVerify(exactly = 1) { journalfoeringRepository.sletteMidlertidigLagretData("1") }
        coVerify(exactly = 1) { journalfoeringRepository.sletteMidlertidigLagretData("2") }
        client.close()
    }

    @Test
    fun `Kan hente journalpostId`() {
        setProperties()

        val rapporteringsperiodeId = UUIDv7.newUuid().toString()
        val journalpostId = 1234567890L

        // Mock
        val journalfoeringRepository = mockk<JournalfoeringRepository>()
        coEvery { journalfoeringRepository.hentJournalpostId(eq(rapporteringsperiodeId)) } returns listOf(journalpostId)

        val kallLoggService = mockk<KallLoggService>()
        val pdlService = mockk<PdlService>()

        val journalfoeringService =
            JournalfoeringService(
                journalfoeringRepository,
                kallLoggService,
                pdlService,
                createHttpClient(MockEngine { _ -> respond("", HttpStatusCode.OK) }),
            )

        val hentetJournalposter =
            runBlocking {
                journalfoeringService.hentJournalpostId(rapporteringsperiodeId)
            }

        hentetJournalposter.size shouldBe 1
        hentetJournalposter[0] shouldBe journalpostId
    }

    private fun setProperties() {
        System.setProperty(
            "DB_JDBC_URL",
            "${database.jdbcUrl}&user=${database.username}&password=${database.password}",
        )
        System.setProperty("GITHUB_SHA", backendGithubSha)
    }

    private fun test(
        endring: Boolean = false,
        ansvarligSystem: AnsvarligSystem = AnsvarligSystem.ARENA,
    ) {
        setProperties()

        // Mock
        val message = slot<String>()
        val rapidsConnection = mockk<RapidsConnection>()
        justRun { rapidsConnection.publish(eq(ident), capture(message)) }

        val journalfoeringRepository = mockk<JournalfoeringRepository>()
        coEvery { journalfoeringRepository.lagreJournalpostData(eq(2), eq(3), eq("1")) } just runs
        coEvery { journalfoeringRepository.hentMidlertidigLagretData() } returns emptyList()

        val kallLoggService = mockk<KallLoggService>()
        coEvery { kallLoggService.lagreKafkaUtKallLogg(any()) } returns 1
        every { kallLoggService.lagreRequest(eq(1), any()) } just runs

        val pdlService = mockk<PdlService>()
        coEvery { pdlService.hentNavn(any()) } returns navn

        // Mock svar fra PDFgenerator
        val pdf =
            if (endring) {
                this::class.java.getResource("/korrigert_expected.pdf")!!.readBytes()
            } else {
                this::class.java.getResource("/expected.pdf")!!.readBytes()
            }

        val mockPdfGeneratorEngine =
            MockEngine { _ ->
                respond(
                    content = ByteReadChannel(pdf),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/pdf"),
                )
            }

        // Opprett
        val journalfoeringService =
            JournalfoeringService(
                journalfoeringRepository,
                kallLoggService,
                pdlService,
                createHttpClient(mockPdfGeneratorEngine),
            )

        val rapporteringsperiode = createRapporteringsperiode(endring)

        runBlocking {
            mockkObject(ApplicationBuilder) {
                every { getRapidsConnection() } returns rapidsConnection

                // Kjør
                journalfoeringService.journalfoer(
                    ident,
                    loginLevel,
                    headers,
                    rapporteringsperiode,
                    ansvarligSystem,
                )
            }

            // Sjekk
            checkPdfGeneratorRequest(mockPdfGeneratorEngine)
            checkMessage(endring, message.captured, rapporteringsperiode)
        }
    }

    private fun createRapporteringsperiode(
        endring: Boolean,
        html: String? = null,
    ): Rapporteringsperiode {
        val fom = LocalDate.of(2024, 6, 24)

        return Rapporteringsperiode(
            id = "1",
            type = KortType.Ordinaert,
            periode = Periode(fom, fom.plusDays(13)),
            dager =
                listOf(
                    Dag(
                        fom,
                        listOf(
                            Aktivitet(
                                UUIDv7.newUuid(),
                                Aktivitet.AktivitetsType.Arbeid,
                                "PT07H30M",
                            ),
                        ),
                        1,
                    ),
                    Dag(
                        fom.plusDays(1),
                        listOf(
                            Aktivitet(
                                UUIDv7.newUuid(),
                                Aktivitet.AktivitetsType.Syk,
                                null,
                            ),
                        ),
                        2,
                    ),
                ),
            kanSendesFra = fom.plusDays(12),
            sisteFristForTrekk = fom.plusDays(20),
            kanSendes = true,
            kanEndres = true,
            bruttoBelop = 0.0,
            begrunnelseEndring = if (endring) "Begrunnelse" else null,
            status = TilUtfylling,
            mottattDato = LocalDate.now(),
            registrertArbeidssoker = true,
            originalId = if (endring) "123" else null,
            rapporteringstype = null,
            html = html,
            opprettetAv = OpprettetAv.Dagpenger,
        )
    }

    private fun checkPdfGeneratorRequest(engine: MockEngine) {
        engine.requestHistory.size shouldBe 1

        val request = engine.requestHistory.first()
        request.url.toString() shouldBe "https://pdf-generator/v2/convert-html-to-pdf/dagpengemeldekort"
        request.headers[HttpHeaders.Authorization] shouldBe "Bearer $PDF_GENERATOR_TOKEN"
    }

    private fun checkMessage(
        endring: Boolean,
        message: String,
        rapporteringsperiode: Rapporteringsperiode,
    ) {
        val jsonNode = objectMapper.readTree(message)

        jsonNode.get("@event_name").asString() shouldBe "behov"
        jsonNode
            .get("@behov")
            .asIterable()
            .iterator()
            .next()
            .asString() shouldBe journalføringBehov

        val behov = jsonNode.get(journalføringBehov)
        behov.get("periodeId").asInt() shouldBe 1

        if (endring) {
            behov.get("brevkode").asString() shouldBe "NAV 00-10.03"
            behov.get("tittel").asString() shouldBe
                "Korrigert meldekort for uke 26 - 27 (24.06.2024 - 07.07.2024) elektronisk mottatt av Nav"
        } else {
            behov.get("brevkode").asString() shouldBe "NAV 00-10.02"
            behov.get("tittel").asString() shouldBe "Meldekort for uke 26 - 27 (24.06.2024 - 07.07.2024) elektronisk mottatt av Nav"
        }

        checkJson(behov.get("json").asString(), rapporteringsperiode)
        checkPdf(endring, behov.get("pdf").asString())

        val to = behov.get("tilleggsopplysninger")

        to.get(0).get("first").asString() shouldBe "periodeId"
        to.get(0).get("second").asString() shouldBe rapporteringsperiode.id
        to.get(1).get("first").asString() shouldBe "kanSendesFra"
        to.get(1).get("second").asString() shouldBe rapporteringsperiode.kanSendesFra.format(DateTimeFormatter.ISO_DATE)
        to.get(2).get("first").asString() shouldBe "userAgent"
        to.get(2).get("second").asString() shouldBe userAgent
        to.get(3).get("first").asString() shouldBe "frontendGithubSha"
        to.get(3).get("second").asString() shouldBe frontendGithubSha
        to.get(4).get("first").asString() shouldBe "backendGithubSha"
        to.get(4).get("second").asString() shouldBe backendGithubSha
        to.get(5).get("first").asString() shouldBe "loginLevel"
        to.get(5).get("second").asInt() shouldBe loginLevel
    }

    private fun checkJson(
        json: String,
        opprineligRapporteringsperiode: Rapporteringsperiode,
    ) {
        val rapporteringsperiode =
            objectMapper.readValue(
                json,
                Rapporteringsperiode::class.java,
            )

        rapporteringsperiode shouldBeEqual opprineligRapporteringsperiode
    }

    private fun checkPdf(
        endring: Boolean,
        base64EncodedPdf: String,
    ) {
        var expectedFilePath = "src/test/resources/expected.pdf"
        var actualFilePath = "actual.pdf"
        var diffFilePath = "diffOutput" // Uten .pdf

        if (endring) {
            expectedFilePath = "src/test/resources/korrigert_expected.pdf"
            actualFilePath = "korrigert_actual.pdf"
            diffFilePath = "korrigert_diffOutput" // Uten .pdf
        }

        // Henter generert pdf vi har sendt
        val pdf = Base64.getDecoder().decode(base64EncodedPdf)

        val actualFile = File(actualFilePath)
        actualFile.writeBytes(pdf)

        val diffFile = File("$diffFilePath.pdf")

        // Sammenligner
        val equal =
            PdfComparator<CompareResultImpl>(expectedFilePath, actualFilePath)
                .withIgnore(PageArea(1, 680, 890, 1050, 940))
                .compare()
                .writeTo(diffFilePath)

        if (!equal) {
            throw Exception("PDFene er ikke like")
        }

        actualFile.delete()
        diffFile.delete()
    }
}
