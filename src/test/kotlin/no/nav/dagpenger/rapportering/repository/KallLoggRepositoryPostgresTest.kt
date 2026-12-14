package no.nav.dagpenger.rapportering.repository

import io.kotest.matchers.shouldBe
import kotliquery.queryOf
import kotliquery.sessionOf
import no.nav.dagpenger.rapportering.model.KallLogg
import no.nav.dagpenger.rapportering.repository.Postgres.dataSource
import no.nav.dagpenger.rapportering.repository.Postgres.withMigratedDb
import org.junit.jupiter.api.Test
import java.time.LocalDateTime

class KallLoggRepositoryPostgresTest {
    private val kallLoggRepository = KallLoggRepositoryPostgres(dataSource)

    @Test
    fun `lagrer ident med 11 tegn uendret`() {
        withMigratedDb {
            val id = kallLoggRepository.lagreKallLogg(kallLogg(ident = "01020312345"))

            hentIdent(id) shouldBe "01020312345"
        }
    }

    @Test
    fun `forkorter ident som er lengre enn 11 tegn`() {
        withMigratedDb {
            // Maskin-til-maskin-tokens har UUID i sub
            val id = kallLoggRepository.lagreKallLogg(kallLogg(ident = "68219fd0-98d1-4ae9-8ddd-19bca28de5ee"))

            hentIdent(id) shouldBe "68219fd0-98"
        }
    }

    @Test
    fun `fjerner null-tegn før ident forkortes`() {
        withMigratedDb {
            val id = kallLoggRepository.lagreKallLogg(kallLogg(ident = "\u000001020\u0000312345"))

            hentIdent(id) shouldBe "01020312345"
        }
    }

    private fun kallLogg(ident: String) =
        KallLogg(
            korrelasjonId = "korrelasjonId",
            tidspunkt = LocalDateTime.now(),
            type = "REST",
            kallRetning = "UT",
            method = "GET",
            operation = "/test",
            status = 200,
            kallTid = 1,
            request = "request",
            response = "response",
            ident = ident,
            logginfo = "",
        )

    private fun hentIdent(kallLoggId: Long): String? =
        sessionOf(dataSource).use { session ->
            session.run(
                queryOf("SELECT ident FROM kall_logg WHERE kall_logg_id = ?", kallLoggId)
                    .map { it.string("ident") }
                    .asSingle,
            )
        }
}
