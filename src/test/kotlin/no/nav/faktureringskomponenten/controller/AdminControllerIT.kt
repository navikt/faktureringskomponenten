package no.nav.faktureringskomponenten.controller

import com.nimbusds.jose.JOSEObjectType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import net.javacrumbs.shedlock.core.LockConfiguration
import net.javacrumbs.shedlock.core.LockProvider
import no.nav.faktureringskomponenten.controller.dto.*
import no.nav.faktureringskomponenten.domain.models.Fakturaserie
import no.nav.faktureringskomponenten.domain.models.FakturaserieIntervall
import no.nav.faktureringskomponenten.domain.models.FakturaserieStatus
import no.nav.faktureringskomponenten.domain.models.FakturaserieTestFactory
import no.nav.faktureringskomponenten.domain.models.FakturaStatus
import no.nav.faktureringskomponenten.domain.models.Innbetalingstype
import no.nav.faktureringskomponenten.domain.models.Fullmektig
import no.nav.faktureringskomponenten.domain.models.forTest
import no.nav.faktureringskomponenten.domain.repositories.FakturaRepository
import no.nav.faktureringskomponenten.domain.repositories.FakturaserieRepository
import no.nav.faktureringskomponenten.exceptions.RessursIkkeFunnetException
import no.nav.faktureringskomponenten.service.AdminService
import no.nav.faktureringskomponenten.service.cronjob.FakturaBestillCronjob
import no.nav.faktureringskomponenten.service.integration.kafka.EmbeddedKafkaBase
import no.nav.security.mock.oauth2.MockOAuth2Server
import no.nav.security.mock.oauth2.token.DefaultOAuth2TokenCallback
import no.nav.security.token.support.spring.test.EnableMockOAuth2Server
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.test.web.reactive.server.expectBody
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Duration
import java.time.Instant
import java.time.LocalDate

@Testcontainers
@ActiveProfiles("itest", "embeded-kafka")
@AutoConfigureWebTestClient
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnableMockOAuth2Server
class AdminControllerIT(
    @param:Autowired private val webClient: WebTestClient,
    @param:Autowired private val server: MockOAuth2Server,
    @param:Autowired private val fakturaserieRepositoryForTesting: FakturaserieRepositoryForTesting,
    @param:Autowired private val fakturaserieRepository: FakturaserieRepository,
    @param:Autowired private val fakturaRepository: FakturaRepository,
    @param:Autowired private val fakturaBestillCronjob: FakturaBestillCronjob,
    @param:Autowired private val adminService: AdminService,
    @param:Autowired private val lockProvider: LockProvider,
    @param:Value("\${admin.driftsgruppe}") private val driftsgruppeId: String,
    @param:Value("\${admin.console-klient-id}") private val consoleKlientId: String,
) : EmbeddedKafkaBase(fakturaserieRepository) {

    @AfterEach
    fun cleanUp() {
        addCleanUpAction {
            fakturaserieRepositoryForTesting.deleteAll()
        }
    }

    @Test
    fun `hentAvstemmingCsv returnerer CSV med riktig header og data`() {
        val fakturaserieDto = lagFakturaserieDto()

        val fakturaserieReferanse = postLagNyFakturaserieRequest(fakturaserieDto)
            .expectStatus().isOk
            .expectBody<NyFakturaserieResponseDto>()
            .returnResult().responseBody!!.fakturaserieReferanse

        fakturaBestillCronjob.bestillFaktura()

        val csvResponse = hentAvstemmingCsvRequest()
            .expectStatus().isOk
            .expectHeader().contentType("text/csv;charset=UTF-8")
            .expectBody<String>()
            .returnResult().responseBody!!

        val linjer = csvResponse.lines().filter { it.isNotBlank() }
        linjer.size shouldBe 2

        val header = linjer[0]
        header shouldContain "Fullmektig Organisasjonsnummer"
        header shouldContain "Dato Bestilt"
        header shouldContain "Totalbeløp"
        header shouldContain "Faktura Referanse"
        header shouldContain "Fakturaserie Referanse"

        val dataRad = linjer[1]
        dataRad.split(";").size shouldBe 5
        dataRad shouldContain "123456789"
        dataRad shouldContain fakturaserieReferanse
    }

    @Test
    fun `hentAvstemmingCsv returnerer tom CSV når ingen fakturaer finnes`() {
        val csvResponse = hentAvstemmingCsvRequest()
            .expectStatus().isOk
            .expectBody<String>()
            .returnResult().responseBody!!

        csvResponse.lines().filter { it.isNotBlank() }.size shouldBe 1
    }

    @Test
    fun `hentAvstemmingCsv returnerer kun header når fakturaer finnes utenfor perioden`() {
        val fakturaserieDto = lagFakturaserieDto()

        postLagNyFakturaserieRequest(fakturaserieDto)
            .expectStatus().isOk

        fakturaBestillCronjob.bestillFaktura()

        val csvResponse = hentAvstemmingCsvRequest(
            periodeFra = LocalDate.of(2020, 1, 1),
            periodeTil = LocalDate.of(2020, 12, 31)
        )
            .expectStatus().isOk
            .expectBody<String>()
            .returnResult().responseBody!!

        val linjer = csvResponse.lines().filter { it.isNotBlank() }
        linjer.size shouldBe 1
        linjer[0] shouldContain "Fullmektig Organisasjonsnummer"
    }

    @Test
    fun `ombestillFaktura med fakturaMottaker oppdaterer fullmektig i databasen`() {
        val fakturaserieDto = lagFakturaserieDto()

        val fakturaserieReferanse = postLagNyFakturaserieRequest(fakturaserieDto)
            .expectStatus().isOk
            .expectBody<NyFakturaserieResponseDto>()
            .returnResult().responseBody!!.fakturaserieReferanse

        fakturaBestillCronjob.bestillFaktura()

        val fakturaserie = fakturaserieRepositoryForTesting.findByReferanseEagerly(fakturaserieReferanse)!!
        val fakturaReferanse = fakturaserie.faktura.first().referanseNr

        val faktura = fakturaRepository.findByReferanseNr(fakturaReferanse)!!
        faktura.status = FakturaStatus.FEIL
        fakturaRepository.saveAndFlush(faktura)

        val nyMottaker = "987654321"
        postOmbestillFakturaRequest(fakturaReferanse, nyMottaker)
            .expectStatus().isOk

        val oppdatertFakturaserie = fakturaserieRepositoryForTesting.findByReferanseEagerly(fakturaserieReferanse)!!
        oppdatertFakturaserie.fullmektig?.organisasjonsnummer shouldBe nyMottaker
    }

    @Test
    fun `ombestillFaktura uten fakturaMottaker endrer ikke fullmektig`() {
        val opprinneligMottaker = "123456789"
        val fakturaserieDto = lagFakturaserieDto(
            fullmektig = FullmektigDto(null, opprinneligMottaker)
        )

        val fakturaserieReferanse = postLagNyFakturaserieRequest(fakturaserieDto)
            .expectStatus().isOk
            .expectBody<NyFakturaserieResponseDto>()
            .returnResult().responseBody!!.fakturaserieReferanse

        fakturaBestillCronjob.bestillFaktura()

        val fakturaserie = fakturaserieRepositoryForTesting.findByReferanseEagerly(fakturaserieReferanse)!!
        val fakturaReferanse = fakturaserie.faktura.first().referanseNr

        val faktura = fakturaRepository.findByReferanseNr(fakturaReferanse)!!
        faktura.status = FakturaStatus.FEIL
        fakturaRepository.saveAndFlush(faktura)

        postOmbestillFakturaRequest(fakturaReferanse, null)
            .expectStatus().isOk

        val oppdatertFakturaserie = fakturaserieRepositoryForTesting.findByReferanseEagerly(fakturaserieReferanse)!!
        oppdatertFakturaserie.fullmektig?.organisasjonsnummer shouldBe opprinneligMottaker
    }

    @Test
    fun `endreFødselsnummer oppdaterer fødselsnummer på fakturaserie`() {
        val fakturaserieDto = lagFakturaserieDto(fodselsnummer = "12345678911")

        val fakturaserieReferanse = postLagNyFakturaserieRequest(fakturaserieDto)
            .expectStatus().isOk
            .expectBody<NyFakturaserieResponseDto>()
            .returnResult().responseBody!!.fakturaserieReferanse

        val nyttFødselsnummer = "99887766554"
        putEndreFødselsnummerRequest(fakturaserieReferanse, nyttFødselsnummer)
            .expectStatus().isOk

        val oppdatertFakturaserie = fakturaserieRepositoryForTesting.findByReferanseEagerly(fakturaserieReferanse)!!
        oppdatertFakturaserie.fodselsnummer shouldBe nyttFødselsnummer
        oppdatertFakturaserie.endretAv shouldBe NAV_IDENT
        oppdatertFakturaserie.endretTidspunkt.shouldNotBeNull()
    }

    @Test
    fun `endreFødselsnummer feiler med ugyldig fødselsnummer`() {
        val fakturaserieDto = lagFakturaserieDto()

        val fakturaserieReferanse = postLagNyFakturaserieRequest(fakturaserieDto)
            .expectStatus().isOk
            .expectBody<NyFakturaserieResponseDto>()
            .returnResult().responseBody!!.fakturaserieReferanse

        putEndreFødselsnummerRequest(fakturaserieReferanse, "123")
            .expectStatus().isBadRequest
    }

    @Test
    fun `endreFødselsnummer feiler når fakturaserie ikke finnes`() {
        putEndreFødselsnummerRequest("finnes-ikke", "99887766554")
            .expectStatus().isNotFound
    }

    @Test
    fun `endreStatusPaAlleFakturaerIFakturaserie er ikke tilgjengelig utenfor testmiljø`() {
        val fakturaserieReferanse = postLagNyFakturaserieRequest(lagFakturaserieDto())
            .expectStatus().isOk
            .expectBody<NyFakturaserieResponseDto>()
            .returnResult().responseBody!!.fakturaserieReferanse

        postEndreStatusPaAlleFakturaerRequest(fakturaserieReferanse, FakturaStatus.BESTILT)
            .expectStatus().isForbidden
            .expectBody<String>()
            .returnResult().responseBody!! shouldContain "kun tilgjengelig i testmiljø"

        val fakturaer = fakturaRepository.findByFakturaserieReferanse(fakturaserieReferanse)
        fakturaer.forEach { it.status shouldBe FakturaStatus.OPPRETTET }
    }

    @Test
    fun `endreStatusPaAlleFakturaer endrer status på samtlige fakturaer i fakturaserien`() {
        val fakturaserieDto = lagFakturaserieDto(
            intervall = FakturaserieIntervall.MANEDLIG,
            fakturaseriePeriode = listOf(
                FakturaseriePeriodeDto.forTest {
                    månedspris = 1000
                    startDato = LocalDate.now().plusMonths(1).withDayOfMonth(1)
                    sluttDato = LocalDate.now().plusMonths(3).withDayOfMonth(28)
                    beskrivelse = "Test beskrivelse"
                }
            )
        )

        val fakturaserieReferanse = postLagNyFakturaserieRequest(fakturaserieDto)
            .expectStatus().isOk
            .expectBody<NyFakturaserieResponseDto>()
            .returnResult().responseBody!!.fakturaserieReferanse

        val fakturaerFør = fakturaRepository.findByFakturaserieReferanse(fakturaserieReferanse)
        fakturaerFør.size shouldBe 3
        fakturaerFør.forEach { it.status shouldBe FakturaStatus.OPPRETTET }

        val endrede = adminService.endreStatusPaAlleFakturaer(
            fakturaserieReferanse,
            FakturaStatus.BESTILT
        )
        endrede.size shouldBe 3

        fakturaRepository.findByFakturaserieReferanse(fakturaserieReferanse)
            .forEach { it.status shouldBe FakturaStatus.BESTILT }

        // Kjøres på nytt: ingen fakturaer skal endres når de allerede har ønsket status
        adminService.endreStatusPaAlleFakturaer(
            fakturaserieReferanse,
            FakturaStatus.BESTILT
        ).size shouldBe 0
    }

    @Test
    fun `endreStatusPaAlleFakturaer returnerer tom liste for fakturaserie uten fakturaer`() {
        val fakturaserieReferanse = "tom-fakturaserie-${System.nanoTime()}"
        fakturaserieRepository.save(
            Fakturaserie(
                referanse = fakturaserieReferanse,
                fodselsnummer = "12345678911",
                referanseBruker = "Nasse Nøff",
                referanseNAV = "NAV referanse",
                faktura = mutableListOf()
            )
        )

        adminService.endreStatusPaAlleFakturaer(fakturaserieReferanse, FakturaStatus.BESTILT)
            .shouldBeEmpty()
    }

    @Test
    fun `endreStatusPaAlleFakturaer feiler når fakturaserie ikke finnes`() {
        shouldThrow<RessursIkkeFunnetException> {
            adminService.endreStatusPaAlleFakturaer("finnes-ikke", FakturaStatus.BESTILT)
        }
    }

    @Test
    fun `bestillKlareFakturaer er ikke tilgjengelig utenfor testmiljø`() {
        val fakturaserieReferanse = postLagNyFakturaserieRequest(lagFakturaserieDto())
            .expectStatus().isOk
            .expectBody<NyFakturaserieResponseDto>()
            .returnResult().responseBody!!.fakturaserieReferanse

        postBestillKlareFakturaerRequest()
            .expectStatus().isForbidden
            .expectBody<String>()
            .returnResult().responseBody!! shouldContain "kun tilgjengelig i testmiljø"

        fakturaRepository.findByFakturaserieReferanse(fakturaserieReferanse)
            .forEach { it.status shouldBe FakturaStatus.OPPRETTET }
    }

    @Test
    fun `bestillFakturaUmiddelbart setter dagens dato og bestiller fakturaen med en gang`() {
        val fakturaReferanse = opprettFakturaMedBestillingsdatoFremITid()

        val respons = postBestillFakturaUmiddelbartRequest(fakturaReferanse)
            .expectStatus().isOk
            .expectBody<BestillFakturaResponse>()
            .returnResult().responseBody!!

        respons.bestillingsDato shouldBe LocalDate.now()
        respons.forrigeBestillingsDato.isAfter(LocalDate.now()) shouldBe true
        fakturaRepository.findByReferanseNr(fakturaReferanse)!!.run {
            datoBestilt shouldBe LocalDate.now()
            status shouldBe FakturaStatus.BESTILT
        }
    }

    @Test
    fun `bestillFakturaUmiddelbart avviser faktura som allerede er bestilt`() {
        val fakturaReferanse = opprettFakturaMedBestillingsdatoFremITid()
        postBestillFakturaUmiddelbartRequest(fakturaReferanse)
            .expectStatus().isOk

        postBestillFakturaUmiddelbartRequest(fakturaReferanse)
            .expectStatus().isBadRequest
            .expectBody<String>()
            .returnResult().responseBody!! shouldContain "BESTILT"
    }

    @Test
    fun `bestillFakturaUmiddelbart avviser avbrutt faktura i erstattet fakturaserie`() {
        val fakturaReferanse = opprettFakturaMedBestillingsdatoFremITid()
        val faktura = fakturaRepository.findByReferanseNr(fakturaReferanse)!!
        faktura.status = FakturaStatus.AVBRUTT
        fakturaRepository.saveAndFlush(faktura)

        postBestillFakturaUmiddelbartRequest(fakturaReferanse)
            .expectStatus().isBadRequest
            .expectBody<String>()
            .returnResult().responseBody!! shouldContain "AVBRUTT"

        fakturaRepository.findByReferanseNr(fakturaReferanse)!!.status shouldBe FakturaStatus.AVBRUTT
    }

    @Test
    fun `bestillFakturaUmiddelbart gir 404 når fakturaen ikke finnes`() {
        postBestillFakturaUmiddelbartRequest("finnes-ikke")
            .expectStatus().isNotFound
    }

    @Test
    fun `bestillFakturaUmiddelbart og endreBestillingsdato gir 409 når cronjobben holder låsen`() {
        val fakturaReferanse = opprettFakturaMedBestillingsdatoFremITid()
        val opprinneligDato = fakturaRepository.findByReferanseNr(fakturaReferanse)!!.datoBestilt
        val lås = lockProvider.lock(
            LockConfiguration(Instant.now(), FakturaBestillCronjob.BESTILL_FAKTURA_LOCK_NAME, Duration.ofMinutes(1), Duration.ZERO)
        ).get()

        try {
            postBestillFakturaUmiddelbartRequest(fakturaReferanse)
                .expectStatus().isEqualTo(409)
            putEndreBestillingsdatoRequest(fakturaReferanse, LocalDate.now().plusDays(3))
                .expectStatus().isEqualTo(409)
        } finally {
            lås.unlock()
        }

        fakturaRepository.findByReferanseNr(fakturaReferanse)!!.run {
            status shouldBe FakturaStatus.OPPRETTET
            datoBestilt shouldBe opprinneligDato
        }
    }

    @Test
    fun `bestillFakturaUmiddelbart gir 500 og ruller tilbake når bestillingen feiler`() {
        val opprinneligDato = LocalDate.now().plusMonths(2)
        // Faktura uten fakturalinjer får ikke laget beskrivelse, så bestillingen kaster etter at datoen er skrevet
        val fakturaReferanse = fakturaserieRepository.saveAndFlush(
            Fakturaserie.forTest {
                faktura { datoBestilt = opprinneligDato }
            }
        ).faktura.single().referanseNr

        postBestillFakturaUmiddelbartRequest(fakturaReferanse)
            .expectStatus().isEqualTo(500)
            .expectBody<String>()
            .returnResult().responseBody!! shouldContain "Sjekk status på fakturaen"

        fakturaRepository.findByReferanseNr(fakturaReferanse)!!.run {
            status shouldBe FakturaStatus.OPPRETTET
            datoBestilt shouldBe opprinneligDato
        }
    }

    @Test
    fun `endreBestillingsdato setter dato frem i tid uten å bestille`() {
        val fakturaReferanse = opprettFakturaMedBestillingsdatoFremITid()
        val nyDato = LocalDate.now().plusDays(3)

        val respons = putEndreBestillingsdatoRequest(fakturaReferanse, nyDato)
            .expectStatus().isOk
            .expectBody<EndreBestillingsdatoResponse>()
            .returnResult().responseBody!!

        respons.nyBestillingsDato shouldBe nyDato
        respons.forrigeBestillingsDato.isAfter(LocalDate.now()) shouldBe true

        fakturaBestillCronjob.bestillFaktura()

        fakturaRepository.findByReferanseNr(fakturaReferanse)!!.run {
            datoBestilt shouldBe nyDato
            status shouldBe FakturaStatus.OPPRETTET
        }
    }

    @Test
    fun `endreBestillingsdato avviser dagens dato og dato tilbake i tid`() {
        val fakturaReferanse = opprettFakturaMedBestillingsdatoFremITid()
        val opprinneligDato = fakturaRepository.findByReferanseNr(fakturaReferanse)!!.datoBestilt

        putEndreBestillingsdatoRequest(fakturaReferanse, LocalDate.now())
            .expectStatus().isBadRequest
            .expectBody<String>()
            .returnResult().responseBody!! shouldContain "/bestill"
        putEndreBestillingsdatoRequest(fakturaReferanse, LocalDate.now().minusDays(1))
            .expectStatus().isBadRequest

        fakturaRepository.findByReferanseNr(fakturaReferanse)!!.datoBestilt shouldBe opprinneligDato
    }

    @Test
    fun `endreBestillingsdato krever bestillingsdato`() {
        val fakturaReferanse = opprettFakturaMedBestillingsdatoFremITid()

        putEndreBestillingsdatoRequest(fakturaReferanse, bestillingsDato = null)
            .expectStatus().isBadRequest
    }

    @Test
    fun `endreBestillingsdato avviser faktura som allerede er bestilt`() {
        val fakturaReferanse = opprettFakturaMedBestillingsdatoFremITid()
        postBestillFakturaUmiddelbartRequest(fakturaReferanse)
            .expectStatus().isOk

        putEndreBestillingsdatoRequest(fakturaReferanse, LocalDate.now().plusDays(3))
            .expectStatus().isBadRequest
            .expectBody<String>()
            .returnResult().responseBody!! shouldContain "BESTILT"

        fakturaRepository.findByReferanseNr(fakturaReferanse)!!.datoBestilt shouldBe LocalDate.now()
    }

    @Test
    fun `endreBestillingsdato gir 404 når fakturaen ikke finnes`() {
        putEndreBestillingsdatoRequest("finnes-ikke", LocalDate.now().plusDays(3))
            .expectStatus().isNotFound
    }

    @Test
    fun `kansellerFakturaserieUtenKreditering avbryter planlagte fakturaer uten å kreditere bestilte`() {
        val fakturaserie = lagreAktivFakturaserie {
            faktura { status = FakturaStatus.BESTILT; datoBestilt = LocalDate.now().minusMonths(1) }
            faktura { status = FakturaStatus.OPPRETTET; datoBestilt = LocalDate.now().plusDays(1) }
            faktura { status = FakturaStatus.OPPRETTET; datoBestilt = LocalDate.now().plusMonths(3) }
        }
        val (bestilt, planlagt1, planlagt2) = fakturaserie.faktura.map { it.referanseNr }

        val respons = postKansellerUtenKrediteringRequest(fakturaserie.referanse, "Avventer klageinstans")
            .expectStatus().isOk
            .expectBody<KansellerUtenKrediteringResponse>()
            .returnResult().responseBody!!

        respons.forrigeStatus shouldBe FakturaserieStatus.UNDER_BESTILLING
        respons.status shouldBe FakturaserieStatus.KANSELLERT
        respons.avbrutteFakturaReferanser shouldContainExactlyInAnyOrder listOf(planlagt1, planlagt2)
        fakturaserieRepositoryForTesting.findByReferanseEagerly(fakturaserie.referanse)!!.run {
            status shouldBe FakturaserieStatus.KANSELLERT
            kansellertBegrunnelse shouldBe "Avventer klageinstans"
            erstattetMed shouldBe null
            endretAv shouldBe NAV_IDENT
        }
        fakturaRepository.findByReferanseNr(bestilt)!!.status shouldBe FakturaStatus.BESTILT
        fakturaRepository.findByReferanseNr(planlagt1)!!.status shouldBe FakturaStatus.AVBRUTT
        fakturaRepository.findByReferanseNr(planlagt2)!!.status shouldBe FakturaStatus.AVBRUTT
        fakturaserieRepository.findAll().size shouldBe 1
    }

    @Test
    fun `kansellerFakturaserieUtenKreditering krever begrunnelse`() {
        val fakturaserie = lagreAktivFakturaserie {
            faktura { datoBestilt = LocalDate.now().plusDays(1) }
        }

        postKansellerUtenKrediteringRequest(fakturaserie.referanse, " ")
            .expectStatus().isBadRequest

        fakturaserieRepository.findByReferanse(fakturaserie.referanse)!!.status shouldBe FakturaserieStatus.UNDER_BESTILLING
    }

    @Test
    fun `kansellerFakturaserieUtenKreditering gir 404 når fakturaserien ikke finnes`() {
        postKansellerUtenKrediteringRequest("finnes-ikke", "Begrunnelse")
            .expectStatus().isNotFound
    }

    @Test
    fun `kansellerFakturaserieUtenKreditering avviser inaktiv fakturaserie`() {
        val fakturaserie = lagreAktivFakturaserie {
            status = FakturaserieStatus.ERSTATTET
            faktura { datoBestilt = LocalDate.now().plusDays(1) }
        }

        postKansellerUtenKrediteringOgForventAvvisning(fakturaserie, "ERSTATTET")
    }

    @Test
    fun `kansellerFakturaserieUtenKreditering avviser årsavregning`() {
        val fakturaserie = lagreAktivFakturaserie {
            fakturaGjelderInnbetalingstype = Innbetalingstype.AARSAVREGNING
            faktura { datoBestilt = LocalDate.now().plusDays(1) }
        }

        postKansellerUtenKrediteringOgForventAvvisning(fakturaserie, "AARSAVREGNING")
    }

    @Test
    fun `kansellerFakturaserieUtenKreditering avviser fakturaserie med kreditnota`() {
        val fakturaserie = lagreAktivFakturaserie {
            faktura { status = FakturaStatus.BESTILT; erKreditnota = true }
            faktura { datoBestilt = LocalDate.now().plusDays(1) }
        }

        postKansellerUtenKrediteringOgForventAvvisning(fakturaserie, "kreditnota")
    }

    @Test
    fun `kansellerFakturaserieUtenKreditering avviser planlagt faktura med bestillingsdato i dag`() {
        val fakturaserie = lagreAktivFakturaserie {
            faktura { datoBestilt = LocalDate.now() }
            faktura { datoBestilt = LocalDate.now().plusMonths(3) }
        }

        postKansellerUtenKrediteringOgForventAvvisning(fakturaserie, "bestillingsdato i dag")
    }

    @Test
    fun `krediterFaktura returnerer verken seriens eller fullmektigens fødselsnummer`() {
        val serie = lagreAktivFakturaserie {
            fullmektig = Fullmektig(fodselsnummer = "05819123936")
            faktura {
                status = FakturaStatus.BESTILT
                fakturaLinje { månedspris = 1000 }
            }
        }

        val response = webClient.post()
            .uri("/admin/faktura/${serie.faktura.single().referanseNr}/krediter")
            .header("Nav-User-Id", NAV_IDENT)
            .headers { it.setBearerAuth(requireNotNull(token())) }
            .exchange()
            .expectStatus().isOk
            .expectBody<FakturaserieResponseDto>()
            .returnResult().responseBody!!

        response.fodselsnummer shouldBe ""
        response.fullmektig shouldBe FullmektigDto(null, null)
    }

    @Test
    fun `hentErstattetMed returnerer erstatter uten fødselsnummer`() {
        val nyFakturaserie = fakturaserieRepository.saveAndFlush(
            Fakturaserie.forTest {
                referanse = "ny-serie"
                fullmektig = Fullmektig(fodselsnummer = "05819123936")
            }
        )
        val gammelFakturaserie = Fakturaserie.forTest { referanse = "gammel-serie" }
        gammelFakturaserie.erstattMed(nyFakturaserie)
        fakturaserieRepository.saveAndFlush(gammelFakturaserie)

        val response = hentErstattetMedRequest(gammelFakturaserie.referanse)
            .expectStatus().isOk
            .expectBody<FakturaserieResponseDto>()
            .returnResult().responseBody!!

        response.fakturaserieReferanse shouldBe nyFakturaserie.referanse
        response.fodselsnummer shouldBe ""
        response.fullmektig shouldBe FullmektigDto(null, null)
    }

    @Test
    fun `hentErstattetMed gir 404 når fakturaserien ikke er erstattet`() {
        val fakturaserie = lagreAktivFakturaserie {}

        hentErstattetMedRequest(fakturaserie.referanse)
            .expectStatus().isNotFound
    }

    @Test
    fun `hentErstattetMed gir 404 for kansellert serie med krediteringsserie`() {
        val krediteringsserie = fakturaserieRepository.saveAndFlush(Fakturaserie.forTest { referanse = "krediteringsserie" })
        val serie = Fakturaserie.forTest { referanse = "kansellert-serie" }
        serie.kansellerMed(krediteringsserie)
        fakturaserieRepository.saveAndFlush(serie)

        hentErstattetMedRequest(serie.referanse).expectStatus().isNotFound
    }

    @Test
    fun `hentErstattetMed gir 404 når fakturaserien ikke finnes`() {
        hentErstattetMedRequest("finnes-ikke")
            .expectStatus().isNotFound
    }

    private fun lagreAktivFakturaserie(init: FakturaserieTestFactory.Builder.() -> Unit): Fakturaserie =
        fakturaserieRepository.saveAndFlush(
            Fakturaserie.forTest {
                status = FakturaserieStatus.UNDER_BESTILLING
                init()
            }
        )

    private fun postKansellerUtenKrediteringOgForventAvvisning(fakturaserie: Fakturaserie, forventetÅrsak: String) {
        val statusFør = fakturaserie.faktura.associate { it.referanseNr to it.status }

        postKansellerUtenKrediteringRequest(fakturaserie.referanse, "Begrunnelse")
            .expectStatus().isEqualTo(409)
            .expectBody<String>()
            .returnResult().responseBody!! shouldContain forventetÅrsak

        fakturaserieRepositoryForTesting.findByReferanseEagerly(fakturaserie.referanse)!!.run {
            status shouldBe fakturaserie.status
            kansellertBegrunnelse shouldBe null
            faktura.associate { it.referanseNr to it.status } shouldBe statusFør
        }
    }

    private fun postKansellerUtenKrediteringRequest(
        fakturaserieReferanse: String,
        begrunnelse: String
    ): WebTestClient.ResponseSpec =
        webClient.post()
            .uri("/admin/fakturaserie/$fakturaserieReferanse/kanseller-uten-kreditering")
            .header("Nav-User-Id", NAV_IDENT)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("begrunnelse" to begrunnelse))
            .headers {
                it.set(HttpHeaders.AUTHORIZATION, "Bearer " + token())
            }
            .exchange()

    private fun hentErstattetMedRequest(fakturaserieReferanse: String): WebTestClient.ResponseSpec =
        webClient.get()
            .uri("/admin/fakturaserie/$fakturaserieReferanse/erstattet-med")
            .headers {
                it.set(HttpHeaders.AUTHORIZATION, "Bearer " + token())
            }
            .exchange()

    private fun opprettFakturaMedBestillingsdatoFremITid(): String {
        val periodeStart = LocalDate.now().plusYears(1).withDayOfMonth(1)
        val fakturaserieReferanse = postLagNyFakturaserieRequest(
            lagFakturaserieDto(
                intervall = FakturaserieIntervall.MANEDLIG,
                fakturaseriePeriode = listOf(
                    FakturaseriePeriodeDto.forTest {
                        månedspris = 1000
                        startDato = periodeStart
                        sluttDato = periodeStart.plusMonths(1).minusDays(1)
                        beskrivelse = "Test beskrivelse"
                    }
                )
            )
        )
            .expectStatus().isOk
            .expectBody<NyFakturaserieResponseDto>()
            .returnResult().responseBody!!.fakturaserieReferanse

        val faktura = fakturaRepository.findByFakturaserieReferanse(fakturaserieReferanse).single()
        faktura.status shouldBe FakturaStatus.OPPRETTET
        faktura.datoBestilt.isAfter(LocalDate.now()) shouldBe true
        return faktura.referanseNr
    }

    private fun postBestillFakturaUmiddelbartRequest(fakturaReferanse: String): WebTestClient.ResponseSpec =
        webClient.post()
            .uri("/admin/faktura/$fakturaReferanse/bestill")
            .header("Nav-User-Id", NAV_IDENT)
            .headers {
                it.set(HttpHeaders.AUTHORIZATION, "Bearer " + token())
            }
            .exchange()

    private fun putEndreBestillingsdatoRequest(
        fakturaReferanse: String,
        bestillingsDato: LocalDate?
    ): WebTestClient.ResponseSpec =
        webClient.put()
            .uri { builder ->
                builder.path("/admin/faktura/$fakturaReferanse/bestillingsdato")
                    .apply { bestillingsDato?.let { queryParam("bestillingsDato", it) } }
                    .build()
            }
            .header("Nav-User-Id", NAV_IDENT)
            .headers {
                it.set(HttpHeaders.AUTHORIZATION, "Bearer " + token())
            }
            .exchange()

    private fun postBestillKlareFakturaerRequest(): WebTestClient.ResponseSpec =
        webClient.post()
            .uri("/admin/faktura/bestill")
            .header("Nav-User-Id", NAV_IDENT)
            .headers {
                it.set(HttpHeaders.AUTHORIZATION, "Bearer " + token())
            }
            .exchange()

    private fun postEndreStatusPaAlleFakturaerRequest(
        fakturaserieReferanse: String,
        status: FakturaStatus
    ): WebTestClient.ResponseSpec =
        webClient.post()
            .uri("/admin/fakturaserie/$fakturaserieReferanse/faktura/status?status=$status")
            .header("Nav-User-Id", NAV_IDENT)
            .headers {
                it.set(HttpHeaders.AUTHORIZATION, "Bearer " + token())
            }
            .exchange()

    private fun hentAvstemmingCsvRequest(
        periodeFra: LocalDate = LocalDate.of(2020, 1, 1),
        periodeTil: LocalDate = LocalDate.of(2030, 12, 31)
    ): WebTestClient.ResponseSpec =
        webClient.get()
            .uri("/admin/avstemming/csv?periodeFra=$periodeFra&periodeTil=$periodeTil")
            .headers {
                it.set(HttpHeaders.AUTHORIZATION, "Bearer " + token())
            }
            .exchange()

    private fun putEndreFødselsnummerRequest(
        fakturaserieReferanse: String,
        nyttFødselsnummer: String
    ): WebTestClient.ResponseSpec =
        webClient.put()
            .uri("/admin/fakturaserie/$fakturaserieReferanse/fnr")
            .header("Nav-User-Id", NAV_IDENT)
            .contentType(MediaType.APPLICATION_JSON)
            .bodyValue(mapOf("nyttFnr" to nyttFødselsnummer))
            .headers {
                it.set(HttpHeaders.AUTHORIZATION, "Bearer " + token())
            }
            .exchange()

    private fun postOmbestillFakturaRequest(
        fakturaReferanse: String,
        fakturaMottaker: String?
    ): WebTestClient.ResponseSpec {
        val uri = if (fakturaMottaker != null) {
            "/admin/faktura/$fakturaReferanse/ombestill?fakturaMottaker=$fakturaMottaker"
        } else {
            "/admin/faktura/$fakturaReferanse/ombestill"
        }
        return webClient.post()
            .uri(uri)
            .header("Nav-User-Id", NAV_IDENT)
            .headers {
                it.set(HttpHeaders.AUTHORIZATION, "Bearer " + token())
            }
            .exchange()
    }

    private fun postLagNyFakturaserieRequest(fakturaserieRequestDto: FakturaserieRequestDto): WebTestClient.ResponseSpec =
        webClient.post()
            .uri("/fakturaserier")
            .contentType(MediaType.APPLICATION_JSON)
            .accept(MediaType.APPLICATION_JSON)
            .header("Nav-User-Id", NAV_IDENT)
            .bodyValue(fakturaserieRequestDto)
            .headers {
                it.set(HttpHeaders.CONTENT_TYPE, "application/json")
                it.set(HttpHeaders.AUTHORIZATION, "Bearer " + token())
            }
            .exchange()

    // Adminrutene krever kall fra Console (azp) med driftsgruppe. mock-oauth2-server setter azp til klient-ID-en.
    private fun token(subject: String = "faktureringskomponenten-test"): String? =
        server.issueToken(
            "aad",
            consoleKlientId,
            DefaultOAuth2TokenCallback(
                "aad",
                subject,
                JOSEObjectType.JWT.type,
                listOf("faktureringskomponenten-localhost"),
                mapOf("roles" to "faktureringskomponenten-skriv", "groups" to listOf(driftsgruppeId)),
                3600
            )
        ).serialize()

    companion object {
        const val NAV_IDENT = "Z123456"

        fun lagFakturaserieDto(
            fodselsnummer: String = "12345678911",
            fullmektig: FullmektigDto? = FullmektigDto("11987654321", "123456789"),
            referanseBruker: String = "Nasse Nøff",
            referanseNav: String = "NAV referanse",
            fakturaGjelderInnbetalingstype: Innbetalingstype = Innbetalingstype.TRYGDEAVGIFT,
            intervall: FakturaserieIntervall = FakturaserieIntervall.KVARTAL,
            fakturaseriePeriode: List<FakturaseriePeriodeDto> = listOf(
                FakturaseriePeriodeDto.forTest {
                    månedspris = 1000
                    startDato = LocalDate.of(2023, 1, 1)
                    sluttDato = LocalDate.of(2023, 3, 31)
                    beskrivelse = "Test beskrivelse"
                }
            ),
        ): FakturaserieRequestDto {
            return FakturaserieRequestDto(
                fodselsnummer,
                null,
                fullmektig,
                referanseBruker,
                referanseNav,
                fakturaGjelderInnbetalingstype,
                intervall,
                fakturaseriePeriode
            )
        }
    }
}
