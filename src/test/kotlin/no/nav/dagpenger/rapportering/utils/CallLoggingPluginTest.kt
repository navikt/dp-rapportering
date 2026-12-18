package no.nav.dagpenger.rapportering.utils

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotBeBlank
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ExternalServicesBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotliquery.queryOf
import kotliquery.sessionOf
import no.nav.dagpenger.rapportering.api.ApiTestSetup
import no.nav.dagpenger.rapportering.api.HttpProblem
import no.nav.dagpenger.rapportering.api.RapporteringstypeRequest
import no.nav.dagpenger.rapportering.api.doGet
import no.nav.dagpenger.rapportering.api.doPost
import no.nav.dagpenger.rapportering.api.doPostAndReceive
import no.nav.dagpenger.rapportering.api.rapporteringsperiodeFor
import no.nav.dagpenger.rapportering.config.Configuration.defaultObjectMapper
import no.nav.dagpenger.rapportering.config.Configuration.journalføringBehov
import no.nav.dagpenger.rapportering.connector.toAdapterRapporteringsperiode
import no.nav.dagpenger.rapportering.model.InnsendingResponse
import no.nav.dagpenger.rapportering.model.KallLogg
import no.nav.dagpenger.rapportering.model.Person
import no.nav.dagpenger.rapportering.repository.Postgres.dataSource
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CallLoggingPluginTest : ApiTestSetup() {
    private val ident = "0102031234"
    private val rapporteringsperiode = rapporteringsperiodeFor(id = "123", registrertArbeidssoker = true)
    private val rapporteringsperiodeString = defaultObjectMapper.writeValueAsString(rapporteringsperiode)
    private val sendinnResponse =
        defaultObjectMapper.writeValueAsString(
            InnsendingResponse(id = "123", status = "OK", feil = emptyList()),
        )
    private val personResponse = defaultObjectMapper.writeValueAsString(Person(1L, "TESTESSEN", "TEST", "NO", "EMELD"))

    @Test
    fun `Kan lagre get request og response`() =
        setUpTestApplication {
            externalServices {
                meldepliktAdapter()
            }

            val path = "/rapporteringsperioder"
            val token = issueToken(ident)
            client.doGet(path, token)

            val list = hentAlleFullforteKallLogg()

            list.size shouldBe 2
            list[0].type shouldBe "REST"
            list[0].kallRetning shouldBe "INN"
            list[0].method shouldBe "GET"
            list[0].operation shouldBe path
            list[0].status shouldBe 200
            list[0].request shouldStartWith "GET localhost:80$path HTTP/1.1"
            list[0].request shouldContain "${HttpHeaders.Authorization}: <hidden>"
            list[0].request shouldNotContain token
            list[0].response shouldStartWith "200 OK"
            list[0].ident shouldBe ident
            list[0].logginfo shouldBe ""

            list[1].type shouldBe "REST"
            list[1].kallRetning shouldBe "UT"
            list[1].method shouldBe "GET"
            list[1].operation shouldBe path
            list[1].status shouldBe 200
            list[1].request shouldStartWith "GET https://meldeplikt-adapter:443/rapporteringsperioder"
            list[1].request shouldContain "${HttpHeaders.Authorization}: <hidden>"
            list[1].request shouldNotContain "Bearer"
            list[1].response.trimIndent() shouldBe
                """
                HTTP/1.1 200 OK
                Content-Type: application/json
                Content-Length: ${rapporteringsperiodeString.length + 2}

                [$rapporteringsperiodeString]
                """.trimIndent()
            list[1].ident shouldBe ident
            list[1].logginfo shouldBe ""
        }

    @Test
    fun `Kan lagre post request og response`() =
        setUpTestApplication {
            externalServices {
                meldepliktAdapter()
                pdfGenerator()
                arbeidssokerregisterRecordKey()
                arbeidssokerregisterOppslag()
            }

            val adapterRapporteringsperiodeString =
                defaultObjectMapper.writeValueAsString(
                    rapporteringsperiode.toAdapterRapporteringsperiode(),
                )

            // Lagrer perioden i databasen
            client.doPost("/rapporteringsperiode/123/start", issueToken(ident))

            val path = "/rapporteringsperiode"
            val token = issueToken(ident)
            client.doPost(path, token, rapporteringsperiode)

            val list = hentAlleFullforteKallLogg()

            list.size shouldBe 9
            list[2].type shouldBe "REST"
            list[2].kallRetning shouldBe "INN"
            list[2].method shouldBe "POST"
            list[2].operation shouldBe path
            list[2].status shouldBe 200
            list[2].request shouldStartWith "POST localhost:80$path HTTP/1.1"
            list[2].request shouldContain rapporteringsperiodeString
            list[2].request shouldContain "${HttpHeaders.Authorization}: <hidden>"
            list[2].request shouldNotContain token
            list[2].response shouldStartWith "200 OK"
            list[2].ident shouldBe ident
            list[2].logginfo shouldBe ""

            list[3].type shouldBe "REST"
            list[3].kallRetning shouldBe "UT"
            list[3].method shouldBe "POST"
            list[3].operation shouldBe "/sendinn"
            list[3].status shouldBe 200
            list[3].request shouldStartWith "POST https://meldeplikt-adapter:443/sendinn"
            list[3].request shouldContain "${HttpHeaders.Authorization}: <hidden>"
            list[3].request shouldNotContain "Bearer"
            list[3].request shouldContain adapterRapporteringsperiodeString
            list[3].response.trimIndent() shouldBe
                """
                HTTP/1.1 200 OK
                Content-Type: application/json
                Content-Length: ${sendinnResponse.length}
                
                $sendinnResponse
                """.trimIndent()
            list[3].ident shouldBe ident
            list[3].logginfo shouldBe ""

            list[4].type shouldBe "REST"
            list[4].kallRetning shouldBe "UT"
            list[4].method shouldBe "POST"
            list[4].operation shouldBe "/v2/convert-html-to-pdf/dagpengemeldekort"
            list[4].status shouldBe 200
            list[4].request shouldStartWith "POST https://pdf-generator:443/v2/convert-html-to-pdf/dagpengemeldekort"
            list[4].request shouldContain "${HttpHeaders.Authorization}: <hidden>"
            list[4].request shouldNotContain "Bearer"
            list[4].request shouldContain "Navn: Test Testesen"
            list[4].request shouldContain "Fødselsnummer: $ident"
            list[4].request shouldContain "Meldekort: ${rapporteringsperiode.id}"
            list[4].response.trimIndent() shouldBe
                """
                HTTP/1.1 200 OK
                Content-Type: application/pdf
                Content-Length: 3
                
                PDF
                """.trimIndent()
            list[4].ident shouldBe "" // Det finnes ikke token når vi genererer PDF
            list[4].logginfo shouldBe ""

            list[5].type shouldBe "KAFKA"
            list[5].kallRetning shouldBe "UT"
            list[5].method shouldBe "PUBLISH"
            list[5].operation shouldBe "teamdagpenger.rapid.v1"
            list[5].status shouldBe 200
            list[5].request shouldContain journalføringBehov
            list[5].response shouldBe ""
            list[5].ident shouldBe ident
            list[5].logginfo shouldBe ""

            list[6].type shouldBe "REST"
            list[6].kallRetning shouldBe "UT"
            list[6].method shouldBe "POST"
            list[6].operation shouldBe "/api/v1/record-key"
            list[6].status shouldBe 200
            list[6].request shouldStartWith "POST http://arbeidssokerregister_record_key_url:80/api/v1/record-key"
            list[6].request shouldContain "${HttpHeaders.Authorization}: <hidden>"
            list[6].request shouldNotContain "Bearer"
            list[6].response.trimIndent() shouldBe
                """
                HTTP/1.1 200 OK
                Content-Type: application/json
                Content-Length: 12
                
                { "key": 1 }
                """.trimIndent()
            list[6].ident shouldBe "" // Det finnes ikke token med ident når vi henter record key
            list[6].logginfo shouldBe ""

            list[7].type shouldBe "REST"
            list[7].kallRetning shouldBe "UT"
            list[7].method shouldBe "POST"
            list[7].operation shouldBe "/api/v1/arbeidssoekerperioder"
            list[7].status shouldBe 200
            list[7].request shouldStartWith "POST http://arbeidssokerregister_oppslag_url:80/api/v1/arbeidssoekerperioder"
            list[7].request shouldContain "${HttpHeaders.Authorization}: <hidden>"
            list[7].request shouldNotContain "Bearer"
            list[7].response.trimIndent() shouldBe
                """
                HTTP/1.1 200 OK
                Content-Type: application/json
                Content-Length: 254
                
                [
                  {
                    "periodeId": "68219fd0-98d1-4ae9-8ddd-19bca28de5ee",
                    "startet": {
                      "tidspunkt": "2025-02-04T10:15:30",
                      "utfoertAv": {
                        "type": "Type",
                        "id": "1"
                      },
                      "kilde": "Kilde",
                      "aarsak": "Årsak"
                    }
                  }
                ]
                """.trimIndent()
            list[7].ident shouldBe "" // Det finnes ikke token med ident når vi henter record key
            list[7].logginfo shouldBe ""

            list[8].type shouldBe "KAFKA"
            list[8].kallRetning shouldBe "UT"
            list[8].method shouldBe "PUBLISH"
            list[8].operation shouldBe "teamdagpenger.rapid.v1"
            list[8].status shouldBe 200
            list[8].request shouldContain ""
            list[8].response shouldBe ""
            list[8].ident shouldBe ident
            list[8].logginfo shouldBe ""

            // Alle rader fra samme innkommende request deler korrelasjonId, mens ulike requester har hver sin
            list
                .subList(0, 2)
                .map { it.korrelasjonId }
                .toSet()
                .size shouldBe 1
            list
                .subList(2, 9)
                .map { it.korrelasjonId }
                .toSet()
                .size shouldBe 1
            list[0].korrelasjonId shouldNotBe list[2].korrelasjonId
        }

    @Test
    fun `Hver request får egen korrelasjonId som deles av inn- og utgående kall`() =
        setUpTestApplication {
            externalServices {
                meldepliktAdapter()
            }

            val path = "/rapporteringsperioder"
            client.doGet(path, issueToken(ident))
            client.doGet(path, issueToken(ident))
            client.doGet(path, issueToken(ident))

            val list = hentAlleFullforteKallLogg()

            list.size shouldBe 6
            list.map { it.kallRetning } shouldBe listOf("INN", "UT", "INN", "UT", "INN", "UT")

            val korrelasjonIder =
                list.chunked(2).map { (inn, ut) ->
                    inn.korrelasjonId.shouldNotBeBlank()
                    ut.korrelasjonId shouldBe inn.korrelasjonId
                    inn.korrelasjonId
                }
            korrelasjonIder.toSet().size shouldBe 3
        }

    @Test
    fun `correlationId i feilrespons er samme som korrelasjonId i kall_logg`() =
        setUpTestApplication {
            externalServices {
                meldepliktAdapter()
            }

            val path = "/rapporteringsperiode/999/rapporteringstype"
            val response =
                client.doPostAndReceive<HttpProblem>(path, issueToken(ident), RapporteringstypeRequest("harAktivitet"))

            response.httpResponse.status shouldBe HttpStatusCode.BadRequest

            val inn = hentAlleFullforteKallLogg().single { it.kallRetning == "INN" && it.operation == path }
            inn.status shouldBe 400
            response.body.correlationId shouldBe inn.korrelasjonId
        }

    @Test
    fun `Skjuler Authorization-header uavhengig av store og små bokstaver`() =
        setUpTestApplication {
            externalServices {
                meldepliktAdapter()
            }

            val path = "/rapporteringsperioder"
            val token = issueToken(ident)
            client.doGet(path, extraHeaders = listOf("authorization" to "Bearer $token"))

            val list = hentAlleFullforteKallLogg()

            list[0].kallRetning shouldBe "INN"
            list[0].status shouldBe 200
            list[0].request shouldContain "authorization: <hidden>"
            list[0].request shouldNotContain token
        }

    private fun hentKallLogg() =
        sessionOf(dataSource).use { session ->
            session.run(
                queryOf(
                    "SELECT * FROM kall_logg ORDER BY tidspunkt",
                ).map {
                    KallLogg(
                        it.string("korrelasjon_id"),
                        it.localDateTime("tidspunkt"),
                        it.string("type"),
                        it.string("kall_retning"),
                        it.string("method"),
                        it.string("operation"),
                        it.int("status"),
                        it.long("kalltid"),
                        it.string("request"),
                        it.string("response"),
                        it.string("ident"),
                        it.string("logginfo"),
                    )
                }.asList,
            )
        }

    // IncomingCallLoggingPlugin stores the response (and status) in the ResponseSent hook.
    // Since Ktor 3.6.3 the test client may receive the response before that hook has completed,
    // so wait until every logged call has been updated with a status before asserting.
    private suspend fun hentAlleFullforteKallLogg(): List<KallLogg> =
        withTimeout(5.seconds) {
            var kallLoggListe = hentKallLogg()
            while (kallLoggListe.isEmpty() || kallLoggListe.any { it.status == 0 }) {
                delay(10.milliseconds)
                kallLoggListe = hentKallLogg()
            }
            kallLoggListe
        }

    private fun ExternalServicesBuilder.meldepliktAdapter() {
        hosts("https://meldeplikt-adapter") {
            routing {
                get("/rapporteringsperioder") {
                    call.response.header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    call.respond(defaultObjectMapper.writeValueAsString(listOf(rapporteringsperiode)))
                }
                get("/person") {
                    call.response.header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    call.respond(personResponse)
                }
                post("/sendinn") {
                    call.response.header(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    call.respond(sendinnResponse)
                }
            }
        }
    }
}
