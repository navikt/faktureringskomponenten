package no.nav.faktureringskomponenten.controller

import tools.jackson.dataformat.csv.CsvMapper
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import mu.KotlinLogging
import no.nav.faktureringskomponenten.config.SubjectHandler
import no.nav.faktureringskomponenten.controller.FakturaserieController.KanselleringRequestDto
import no.nav.faktureringskomponenten.controller.dto.FakturaAdminDto
import no.nav.faktureringskomponenten.controller.dto.FakturaserieResponseDto
import no.nav.faktureringskomponenten.controller.dto.NyFakturaserieResponseDto
import no.nav.faktureringskomponenten.controller.dto.toFakturaAdminDto
import no.nav.faktureringskomponenten.controller.mapper.tilFakturaserieResponseDto
import no.nav.faktureringskomponenten.controller.validators.ErFodselsnummer
import no.nav.faktureringskomponenten.controller.validators.OrganisasjonsnummerValidator
import no.nav.faktureringskomponenten.domain.models.AvstemmingCsvRad
import no.nav.faktureringskomponenten.domain.models.FakturaMottakFeil
import no.nav.faktureringskomponenten.domain.models.FakturaStatus
import no.nav.faktureringskomponenten.domain.models.FakturaserieStatus
import no.nav.faktureringskomponenten.domain.models.Fullmektig
import no.nav.faktureringskomponenten.service.FakturamottakerDto
import no.nav.faktureringskomponenten.domain.repositories.FakturaMottakFeilRepository
import no.nav.faktureringskomponenten.domain.repositories.FakturaRepository
import no.nav.faktureringskomponenten.service.*
import no.nav.faktureringskomponenten.service.integration.kafka.EksternFakturaStatusConsumer
import no.nav.faktureringskomponenten.service.integration.kafka.dto.EksternFakturaStatusDto
import no.nav.security.token.support.core.api.Protected
import org.springframework.beans.factory.annotation.Value
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.ResponseEntity
import org.springframework.validation.annotation.Validated
import org.springframework.web.bind.annotation.*
import java.math.BigDecimal
import java.time.LocalDate
import java.time.Month

private val log = KotlinLogging.logger { }

@Protected
@Validated
@RestController
@RequestMapping("/admin")
class AdminController(
    val fakturaMottakFeilRepository: FakturaMottakFeilRepository,
    val eksternFakturaStatusConsumer: EksternFakturaStatusConsumer,
    val eksternFakturaStatusService: EksternFakturaStatusService,
    val fakturaService: FakturaService,
    val fakturaBestillingService: FakturaBestillingService,
    val adminService: AdminService,
    val adminBestillingService: AdminBestillingService,
    val faktureringService: FakturaserieService,
    val fakturaRepository: FakturaRepository,
    val kanselleringService: KanselleringService
) {

    @Value("\${NAIS_CLUSTER_NAME}")
    private lateinit var naisClusterName: String

    @GetMapping("/faktura/mottak/feil")
    fun hentFakturaMottakFeil(): ResponseEntity<Map<Long?, List<FakturaMottakFeil>>> {
        val groupBy: Map<Long?, List<FakturaMottakFeil>> =
            fakturaMottakFeilRepository.findAll().groupBy { it.kafkaOffset ?: -1 }
        return ResponseEntity.ok(groupBy.toSortedMap(compareBy { it }))
    }

    @PostMapping("/faktura/mottak/consumer/stop")
    fun stoppKafkaConsumer(): ResponseEntity<String> {
        log.info("Stopper faktura mottat consumer")
        eksternFakturaStatusConsumer.stop()
        return ResponseEntity.ok("Stoppet faktura mottat consumer")
    }

    @PostMapping("/faktura/mottak/consumer/start")
    fun startKafkaConsumer(): ResponseEntity<String> {
        log.info("Starter faktura mottak consumer")
        eksternFakturaStatusConsumer.start()
        return ResponseEntity.ok("Startet faktura mottak consumer")
    }

    @PostMapping("/faktura/mottak/consumer/seek/{offset}")
    fun settKafkaOffset(@PathVariable offset: Long): ResponseEntity<String> {
        log.info("setter offset for faktura mottak consumer til: $offset")
        eksternFakturaStatusConsumer.settSpesifiktOffsetPåConsumer(offset)
        return ResponseEntity.ok("satt offset for faktura mottak consumer")
    }

    /**
     * Trigger bestilling av fakturaer on demand. Endepunktet er KUN tilgjengelig i testmiljø.
     */
    @Operation(
        summary = "Trigger bestilling av alle bestillingsklare fakturaer nå",
        description = "Kun tilgjengelig i testmiljø (dev-gcp), ellers 403. " +
            "Gjør det samme som den planlagte jobben (cron), men on demand, slik at man slipper å vente " +
            "på neste kjøring. Bestiller alle fakturaer med status OPPRETTET og datoBestilt til og med " +
            "bestillingsdato. Kjøringen tar samme lås som cronjobben, så den kjører aldri samtidig som jobben; " +
            "får den ikke låsen, svares det 409. Feiler bestillingen av én faktura, fortsetter de øvrige, " +
            "og fakturaen listes under feilede."
    )
    @PostMapping("/faktura/bestill")
    fun bestillKlareFakturaer(
        @Parameter(description = "Bestillingsdato det bestilles til og med. Standard er dagens dato.")
        @RequestParam(required = false)
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
        bestillingsDato: LocalDate?
    ): ResponseEntity<Any> {
        if (naisClusterName != NAIS_CLUSTER_NAME_DEV) {
            log.warn("Endepunktet er kun tilgjengelig i testmiljø")
            return ResponseEntity.status(403).body("Endepunktet er kun tilgjengelig i testmiljø")
        }

        val dato = bestillingsDato ?: LocalDate.now()
        log.info("Admin trigger bestilling av bestillingsklare fakturaer med bestillingsdato til og med $dato")

        val resultat = adminBestillingService.bestillBestillingsklareFakturaer(dato)
            ?: return ResponseEntity.status(409)
                .body("Bestilling av fakturaer kjører allerede, prøv igjen om litt")

        log.info("Admin-trigget bestilling bestilte ${resultat.bestilte.size} fakturaer, ${resultat.feilede.size} feilet")
        return ResponseEntity.ok(
            BestillKlareFakturaerResponse(
                bestillingsDato = dato,
                antallBestilt = resultat.bestilte.size,
                fakturaReferanser = resultat.bestilte,
                antallFeilet = resultat.feilede.size,
                feilede = resultat.feilede
            )
        )
    }

    @Operation(
        summary = "Bestiller én faktura til OEBS umiddelbart",
        description = "Tilgjengelig i alle miljøer. Gjelder kun fakturaer med status OPPRETTET (ellers 400). " +
            "Setter bestillingsdato til dagens dato og sender fakturaen til OEBS med en gang, uten å vente " +
            "på cronjobben. Kjøringen tar samme lås som cronjobben; får den ikke låsen, svares det 409. " +
            "Feiler sendingen, rulles endringen tilbake og det svares 500."
    )
    @PostMapping("/faktura/{fakturaReferanse}/bestill")
    fun bestillFakturaUmiddelbart(@PathVariable fakturaReferanse: String): ResponseEntity<Any> {
        log.info("${innloggetBruker()} bestiller faktura $fakturaReferanse umiddelbart")

        val resultat = try {
            adminBestillingService.bestillUmiddelbart(fakturaReferanse)
        } catch (e: Exception) {
            log.error(e) { "Umiddelbar bestilling av faktura $fakturaReferanse feilet" }
            return ResponseEntity.status(500).body(
                "Bestilling av faktura $fakturaReferanse feilet: ${e.message}. Sjekk status på fakturaen: står den " +
                    "fortsatt som OPPRETTET, er endringen rullet tilbake. Ved tidsavbrudd mot Kafka kan meldingen " +
                    "likevel ha nådd OEBS, og da sender cronjobben den på nytt når bestillingsdatoen er nådd. " +
                    "Flytt i så fall bestillingsdatoen frem med PUT /admin/faktura/$fakturaReferanse/bestillingsdato " +
                    "til det er avklart."
            )
        }

        return when (resultat) {
            null -> låsOpptatt()
            is FakturaAvvist -> avvist(fakturaReferanse, resultat)
            is BestillFakturaResultat.Bestilt -> ResponseEntity.ok(
                BestillFakturaResponse(
                    fakturaReferanse = resultat.fakturaReferanse,
                    forrigeBestillingsDato = resultat.forrigeBestillingsDato,
                    bestillingsDato = resultat.bestillingsDato
                )
            )
        }
    }

    @Operation(
        summary = "Endrer bestillingsdato på én faktura",
        description = "Tilgjengelig i alle miljøer. Gjelder kun fakturaer med status OPPRETTET (ellers 400). " +
            "Setter bare bestillingsdatoen; cronjobben bestiller fakturaen når datoen er nådd. " +
            "bestillingsDato må være frem i tid: cronjobben kjører kl. 04 i prod, så dagens dato ville gitt " +
            "bestilling først i morgen med feil bestillingsdato. Bruk POST …/bestill for å bestille i dag. " +
            "Kjøringen tar samme lås som cronjobben; får den ikke låsen, svares det 409."
    )
    @PutMapping("/faktura/{fakturaReferanse}/bestillingsdato")
    fun endreBestillingsdato(
        @PathVariable fakturaReferanse: String,
        @Parameter(description = "Ny bestillingsdato. Må være frem i tid.")
        @RequestParam
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
        bestillingsDato: LocalDate
    ): ResponseEntity<Any> {
        if (!bestillingsDato.isAfter(LocalDate.now())) {
            return ResponseEntity.status(400).body(
                "Bestillingsdato må være frem i tid. Bruk POST /admin/faktura/$fakturaReferanse/bestill for å bestille i dag"
            )
        }

        log.info("${innloggetBruker()} endrer bestillingsdato på faktura $fakturaReferanse til $bestillingsDato")

        return when (val resultat = adminBestillingService.endreBestillingsdato(fakturaReferanse, bestillingsDato)) {
            null -> låsOpptatt()
            is FakturaAvvist -> avvist(fakturaReferanse, resultat)
            is EndreBestillingsdatoResultat.Endret -> ResponseEntity.ok(
                EndreBestillingsdatoResponse(
                    fakturaReferanse = resultat.fakturaReferanse,
                    forrigeBestillingsDato = resultat.forrigeBestillingsDato,
                    nyBestillingsDato = resultat.nyBestillingsDato
                )
            )
        }
    }

    private fun innloggetBruker(): String = SubjectHandler.getInstance().getTokenUsername() ?: "Ukjent bruker"

    private fun låsOpptatt(): ResponseEntity<Any> =
        ResponseEntity.status(409).body("Bestilling av fakturaer kjører allerede, prøv igjen om litt")

    private fun avvist(fakturaReferanse: String, avvist: FakturaAvvist): ResponseEntity<Any> =
        when (avvist) {
            FakturaAvvist.FinnesIkke -> ResponseEntity.status(404)
                .body("Finner ikke faktura med referanse nr $fakturaReferanse")

            is FakturaAvvist.UgyldigStatus -> ResponseEntity.status(400)
                .body("Faktura med referanse nr $fakturaReferanse har status ${avvist.status}, må ha status OPPRETTET")
        }

    @PostMapping("/faktura/{fakturaReferanse}/ombestill")
    fun ombestillFaktura(
        @PathVariable fakturaReferanse: String,
        @RequestParam(required = false) fakturaMottaker: String?
    ): ResponseEntity<String> {
        log.info("Sender ny melding til OEBS om bestilling av faktura med referanse nr $fakturaReferanse")
        val faktura = fakturaService.hentFaktura(fakturaReferanse)
        if (faktura == null) {
            log.info("Finner ikke faktura med referanse nr $fakturaReferanse")
            return ResponseEntity.status(404)
                .body("Finner ikke faktura med referanse nr $fakturaReferanse")
        }
        if (faktura.status != FakturaStatus.FEIL) {
            log.info("Faktura med referanse nr $fakturaReferanse er ikke i feil status")
            return ResponseEntity.status(400)
                .body("Faktura med referanse nr $fakturaReferanse er ikke i feil status")
        }

        if (fakturaMottaker != null && !OrganisasjonsnummerValidator.erGyldig(fakturaMottaker)) {
            log.info("Ugyldig organisasjonsnummer: $fakturaMottaker")
            return ResponseEntity.status(400)
                .body("Ugyldig organisasjonsnummer: $fakturaMottaker")
        }

        fakturaService.oppdaterFakturaStatus(fakturaReferanse, FakturaStatus.OPPRETTET)

        if (fakturaMottaker != null) {
            val fakturaserie = faktura.fakturaserie
            if (fakturaserie != null) {
                log.info("Oppdaterer fakturaMottaker til $fakturaMottaker for fakturaserie ${fakturaserie.referanse}")
                faktureringService.endreFakturaMottaker(
                    fakturaserie.referanse,
                    FakturamottakerDto(Fullmektig(organisasjonsnummer = fakturaMottaker))
                )
            }
        }

        fakturaBestillingService.bestillFaktura(fakturaReferanse)
        return ResponseEntity.ok("Feilet faktura med referanse nr $fakturaReferanse bestilles på nytt")
    }

    @PostMapping("/faktura/{fakturaReferanse}/krediter")
    fun krediterFaktura(@PathVariable fakturaReferanse: String): FakturaserieResponseDto {
        log.info("Krediterer faktura med referanse nr $fakturaReferanse")

        return adminService.krediterFaktura(fakturaReferanse).tilFakturaserieResponseDto(inkluderFodselsnummer = false)
    }

    /**
     * Simulerer at faktura ikke er betalt innen forfall. Endepunktet er KUN tilgjengelig i testmiljø.
     */
    @PostMapping("/faktura/{fakturaReferanse}/manglende-innbetaling")
    fun simulerManglendeInnbetaling(
        @PathVariable fakturaReferanse: String,
        @RequestParam(required = false, defaultValue = "0") betaltBelop: BigDecimal
    ): ResponseEntity<String> {
        if (naisClusterName != NAIS_CLUSTER_NAME_DEV) {
            log.warn("Endepunktet er kun tilgjengelig i testmiljø")
            return ResponseEntity.status(403)
                .body("Endepunktet er kun tilgjengelig i testmiljø")
        }

        val faktura = fakturaService.hentFaktura(fakturaReferanse) ?: return ResponseEntity.status(404)
            .body("Finner ikke faktura med referanse nr $fakturaReferanse")

        if (faktura.status != FakturaStatus.BESTILT) {
            log.info("Faktura med referanse nr $fakturaReferanse må ha status BESTILT")
            return ResponseEntity.status(400)
                .body("Faktura med referanse nr $fakturaReferanse må ha status BESTILT")
        }

        if (faktura.totalbeløp() <= betaltBelop) {
            log.info("Faktura med referanse nr $fakturaReferanse må ha betalt beløp mindre enn totalbeløp")
            return ResponseEntity.status(400)
                .body("Faktura med referanse nr $fakturaReferanse må ha betalt beløp mindre enn totalbeløp")
        }

        val simulertEksternFakturaStatusDto = EksternFakturaStatusDto(
            fakturaReferanseNr = fakturaReferanse,
            fakturaNummer = (99990000..99999999).random().toString(),
            fakturaBelop = faktura.totalbeløp(),
            ubetaltBelop = faktura.totalbeløp() - betaltBelop,
            status = FakturaStatus.MANGLENDE_INNBETALING,
            dato = LocalDate.now(),
            feilmelding = "Simulert manglende innbetaling"
        )

        eksternFakturaStatusService.håndterEksternFakturaStatusMelding(simulertEksternFakturaStatusDto)

        log.info("Simulert manglende innbetaling for faktura med referanse nr $fakturaReferanse")
        return ResponseEntity.ok("Simulert manglende innbetaling for faktura med referanse nr $fakturaReferanse")
    }

    @PostMapping("/faktura/{fakturaReferanse}/manglende-innbetaling-prod")
    fun simulerManglendeInnbetalingProd(
        @PathVariable fakturaReferanse: String,
        @RequestBody manglendeInnbetalingSimuleringDto: ManglendeInnbetalingSimuleringDto
    ): ResponseEntity<String> {
        val faktura = fakturaService.hentFaktura(fakturaReferanse) ?: return ResponseEntity.status(404)
            .body("Finner ikke faktura med referanse nr $fakturaReferanse")

        if (faktura.status != FakturaStatus.BESTILT) {
            log.info("Faktura med referanse nr $fakturaReferanse må ha status BESTILT")
            return ResponseEntity.status(400)
                .body("Faktura med referanse nr $fakturaReferanse må ha status BESTILT")
        }

        if (faktura.totalbeløp() <= manglendeInnbetalingSimuleringDto.betaltBelop) {
            log.info("Faktura med referanse nr $fakturaReferanse må ha betalt beløp mindre enn totalbeløp")
            return ResponseEntity.status(400)
                .body("Faktura med referanse nr $fakturaReferanse må ha betalt beløp mindre enn totalbeløp")
        }

        val simulertEksternFakturaStatusDto = EksternFakturaStatusDto(
            fakturaReferanseNr = fakturaReferanse,
            fakturaNummer = manglendeInnbetalingSimuleringDto.fakturaNummer,
            fakturaBelop = faktura.totalbeløp(),
            ubetaltBelop = faktura.totalbeløp() - manglendeInnbetalingSimuleringDto.betaltBelop,
            status = FakturaStatus.MANGLENDE_INNBETALING,
            dato = LocalDate.now(),
            feilmelding = "Simulert manglende innbetaling"
        )

        eksternFakturaStatusService.håndterEksternFakturaStatusMelding(simulertEksternFakturaStatusDto)

        log.info("Simulert manglende innbetaling for faktura med referanse nr $fakturaReferanse")
        return ResponseEntity.ok("Simulert manglende innbetaling for faktura med referanse nr $fakturaReferanse")
    }

    /**
     * Endrer status på faktura. Endepunktet er KUN tilgjengelig i testmiljø.
     */
    @PostMapping("/faktura/{fakturaReferanse}/status")
    fun endreFakturastatus(
        @PathVariable fakturaReferanse: String,
        @RequestParam(required = false, defaultValue = "BESTILT") status: FakturaStatus
    ): ResponseEntity<String> {
        if (naisClusterName != NAIS_CLUSTER_NAME_DEV) {
            log.warn("Endepunktet er kun tilgjengelig i testmiljø")
            return ResponseEntity.status(403)
                .body("Endepunktet er kun tilgjengelig i testmiljø")
        }

        val faktura = fakturaService.hentFaktura(fakturaReferanse) ?: return ResponseEntity.status(404)
            .body("Finner ikke faktura med referanse nr $fakturaReferanse")

        if (faktura.status == status) {
            log.info("Faktura med referanse nr $fakturaReferanse har allerede statusen $status")
            return ResponseEntity.status(400)
                .body("Faktura med referanse nr $fakturaReferanse har allerede statusen $status")
        }

        val originalStatus = faktura.status

        fakturaService.oppdaterFakturaStatus(fakturaReferanse, status)

        log.info("Status på faktura $fakturaReferanse har blitt oppdatert fra fra $originalStatus til $status")
        return ResponseEntity.ok("Status på faktura $fakturaReferanse har blitt oppdatert fra fra $originalStatus til $status")
    }

    /**
     * Endrer status på samtlige fakturaer i en fakturaserie. Endepunktet er KUN tilgjengelig i testmiljø.
     */
    @Operation(
        summary = "Endrer status på samtlige fakturaer for en fakturaserie",
        description = "Kun tilgjengelig i testmiljø (dev-gcp), ellers 403. " +
            "Fakturaer som allerede har ønsket status endres ikke, og telles ikke i antallEndret. " +
            "En fakturaserie som finnes, men ikke har fakturaer, gir 200 med antallEndret=0. " +
            "404 gis kun når fakturaserien ikke finnes."
    )
    @PostMapping("/fakturaserie/{fakturaserieReferanse}/faktura/status")
    fun endreStatusPaAlleFakturaerIFakturaserie(
        @PathVariable("fakturaserieReferanse") referanse: String,
        @Parameter(description = "Statusen samtlige fakturaer skal settes til")
        @RequestParam(required = false, defaultValue = "BESTILT") status: FakturaStatus
    ): ResponseEntity<Any> {
        if (naisClusterName != NAIS_CLUSTER_NAME_DEV) {
            log.warn("Endepunktet er kun tilgjengelig i testmiljø")
            return ResponseEntity.status(403).body("Endepunktet er kun tilgjengelig i testmiljø")
        }

        val fakturaserie = faktureringService.hentFakturaserie(referanse)
        val endrede = adminService.endreStatusPaAlleFakturaer(referanse, status)

        return ResponseEntity.ok(
            EndreFakturastatuserResponse(
                fakturaserieReferanse = referanse,
                nyStatus = status,
                antallFakturaerIFakturaserie = fakturaserie.faktura.size,
                antallEndret = endrede.size,
                endredeFakturaReferanser = endrede.map { it.referanseNr }
            )
        )
    }

    @PostMapping("/fakturaserie/{fakturaserieReferanse}/kanseller")
    fun kansellerFakturaserie(
        @PathVariable("fakturaserieReferanse", required = true) referanse: String,
        @RequestBody kanselleringRequest: KanselleringRequestDto
    ): ResponseEntity<NyFakturaserieResponseDto> {
        log.info("Mottatt ADMIN forespørsel om kansellering av fakturaserie: $referanse")
        if (kanselleringRequest.årsavregningRef.isNotEmpty()) {
            log.info("Kansellering av årsavregninger: ${kanselleringRequest.årsavregningRef}")
        }
        //Sjekk at dato er 8. august
        /*if (naisClusterName != NAIS_CLUSTER_NAME_DEV) {
            log.warn("Endepunktet er kun tilgjengelig i testmiljø")
            return ResponseEntity.status(403)
                .body(NyFakturaserieResponseDto("Endepunktet er kun tilgjengelig i testmiljø"))
        }*/

        val dato = LocalDate.now()
        if (dato.month != Month.AUGUST || dato.dayOfMonth != 11 || dato.year != 2025) {
            log.warn("Endepunktet er kun tilgjengelig 11. august")
            return ResponseEntity.status(403)
                .body(NyFakturaserieResponseDto("Endepunkt er kun tilgjengelig 8. august"))
        }

        val nyFakturaserieRefereanse =
            kanselleringService.kansellerFakturaserie(referanse, kanselleringRequest.årsavregningRef, kanselleringRequest.beskrivelse)

        log.info("Kansellert fakturaserie med referanse ${referanse}, Ny fakturaseriereferanse: $nyFakturaserieRefereanse")
        return ResponseEntity.ok(NyFakturaserieResponseDto(nyFakturaserieRefereanse))
    }

    @Operation(
        summary = "Kansellerer en fakturaserie uten å kreditere bestilte fakturaer",
        description = "Tilgjengelig i alle miljøer. Planlagte fakturaer (OPPRETTET) settes til AVBRUTT og " +
            "fakturaserien til KANSELLERT. Bestilte fakturaer krediteres ikke, og det sendes ingenting til OEBS. " +
            "Begrunnelsen lagres på fakturaserien. Etterpå kan fakturaserien verken erstattes eller kanselleres " +
            "fra melosys-api. Krav: begrunnelse er påkrevd (ellers 400), fakturaserien må finnes (ellers 404), " +
            "være aktiv (OPPRETTET eller UNDER_BESTILLING), gjelde TRYGDEAVGIFT, ikke ha kreditnotaer og ikke ha " +
            "planlagte fakturaer med bestillingsdato i dag eller tidligere (ellers 409)."
    )
    @PostMapping("/fakturaserie/{fakturaserieReferanse}/kanseller-uten-kreditering")
    fun kansellerFakturaserieUtenKreditering(
        @PathVariable fakturaserieReferanse: String,
        @Valid @RequestBody request: KansellerUtenKrediteringRequest
    ): ResponseEntity<Any> {
        log.info("${innloggetBruker()} kansellerer fakturaserie $fakturaserieReferanse uten kreditering")

        return when (val resultat = adminService.kansellerFakturaserieUtenKreditering(fakturaserieReferanse, request.begrunnelse)) {
            KansellerUtenKrediteringResultat.FinnesIkke -> ResponseEntity.status(404)
                .body("Finner ikke fakturaserie med referanse $fakturaserieReferanse")

            is KansellerUtenKrediteringResultat.Avvist -> ResponseEntity.status(409)
                .body("Fakturaserie $fakturaserieReferanse ${resultat.årsak}")

            is KansellerUtenKrediteringResultat.Kansellert -> ResponseEntity.ok(
                KansellerUtenKrediteringResponse(
                    fakturaserieReferanse = resultat.fakturaserieReferanse,
                    forrigeStatus = resultat.forrigeStatus,
                    status = resultat.status,
                    avbrutteFakturaReferanser = resultat.avbrutteFakturaReferanser
                )
            )
        }
    }

    @Operation(summary = "Henter fakturaserie på referanse")
    @GetMapping("/fakturaserie/{referanse}")
    fun hentFakturaserie(@PathVariable("referanse") referanse: String): FakturaserieResponseDto {
        return faktureringService.hentFakturaserie(referanse).tilFakturaserieResponseDto(inkluderFodselsnummer = false)
    }

    @Operation(
        summary = "Henter fakturaserien som erstattet den oppgitte serien",
        description = "Følger ett ledd fra en serie med status ERSTATTET. Gir 404 ved ukjent referanse eller " +
            "manglende erstatter. En KANSELLERT serie gir også 404, selv om den har en krediteringsserie. " +
            "Oppslaget avgjør ikke om en faktura kan krediteres."
    )
    @GetMapping("/fakturaserie/{referanse}/erstattet-med")
    fun hentErstattetMed(@PathVariable("referanse") referanse: String): FakturaserieResponseDto =
        faktureringService.hentErstattetMed(referanse).tilFakturaserieResponseDto(inkluderFodselsnummer = false)

    @Operation(summary = "Endrer fødselsnummer på en fakturaserie")
    @PutMapping("/fakturaserie/{referanse}/fnr")
    fun endreFødselsnummer(
        @PathVariable referanse: String,
        @Valid @RequestBody request: EndreFødselsnummerRequest
    ): ResponseEntity<String> {
        log.info("Mottatt forespørsel om endring av fødselsnummer på fakturaserie: $referanse")
        adminService.endreFødselsnummer(referanse, request.nyttFnr)
        return ResponseEntity.ok("Fødselsnummer endret på fakturaserie $referanse")
    }

    @Operation(summary = "Henter faktura med ekstern faktura status og fakturaserie referanse")
    @GetMapping("/faktura/status")
    fun hentFakturaMedStatus(
        @RequestParam status: FakturaStatus
    ): ResponseEntity<List<FakturaAdminDto>> {

        if (status !in listOf(FakturaStatus.FEIL, FakturaStatus.MANGLENDE_INNBETALING)) {
            throw IllegalArgumentException("Kun FEIL og MANGLENDE_INNBETALING er tillatt som status")
        }

        val fakturaer = fakturaService.hentFakturaerMedStatus(status)
        return ResponseEntity.ok(fakturaer.map { it.toFakturaAdminDto() })
    }

    @Operation(
        summary = "Henter avstemmingsdata som CSV for fakturaer med status BESTILT eller MANGLENDE_INNBETALING i en gitt periode",
        description = "Returnerer en CSV-fil med avstemmingsdata filtrert på bestillingsdato. Bruk for eksempel Q1 2024: periodeFra=2024-01-01, periodeTil=2024-03-31"
    )
    @GetMapping("/avstemming/csv", produces = ["text/csv"])
    fun hentAvstemmingCsv(
        @Parameter(description = "Fra-dato for perioden (inklusiv)", example = "2024-01-01")
        @RequestParam periodeFra: LocalDate,
        @Parameter(description = "Til-dato for perioden (inklusiv)", example = "2024-03-31")
        @RequestParam periodeTil: LocalDate
    ): ResponseEntity<String> {
        log.info("Henter avstemmingsdata som CSV for periode $periodeFra - $periodeTil")
        val data = fakturaRepository.hentAvstemmingData(periodeFra, periodeTil)
            .map { AvstemmingCsvRad.fra(it) }

        val csvMapper = CsvMapper()
        val schema = csvMapper
            .schemaFor(AvstemmingCsvRad::class.java)
            .withHeader()
            .withColumnSeparator(';')

        val csv = csvMapper.writer(schema).writeValueAsString(data)

        return ResponseEntity.ok()
            .header("Content-Disposition", "attachment; filename=avstemming_${periodeFra}_${periodeTil}.csv")
            .body(csv)
    }

    companion object {
        private const val NAIS_CLUSTER_NAME_DEV = "dev-gcp"
    }
}

data class ManglendeInnbetalingSimuleringDto(
    val betaltBelop: BigDecimal,
    val fakturaNummer: String
)

data class EndreFakturastatuserResponse(
    val fakturaserieReferanse: String,
    val nyStatus: FakturaStatus,
    val antallFakturaerIFakturaserie: Int,
    val antallEndret: Int,
    val endredeFakturaReferanser: List<String>
)

data class EndreFødselsnummerRequest(
    @field:ErFodselsnummer
    val nyttFnr: String
)

data class KansellerUtenKrediteringRequest(
    @field:NotBlank
    val begrunnelse: String
)

data class KansellerUtenKrediteringResponse(
    val fakturaserieReferanse: String,
    val forrigeStatus: FakturaserieStatus,
    val status: FakturaserieStatus,
    val avbrutteFakturaReferanser: List<String>
)

data class BestillKlareFakturaerResponse(
    val bestillingsDato: LocalDate,
    val antallBestilt: Int,
    val fakturaReferanser: List<String>,
    val antallFeilet: Int,
    val feilede: List<FeiletBestilling>
)

data class EndreBestillingsdatoResponse(
    val fakturaReferanse: String,
    val forrigeBestillingsDato: LocalDate,
    val nyBestillingsDato: LocalDate
)

data class BestillFakturaResponse(
    val fakturaReferanse: String,
    val forrigeBestillingsDato: LocalDate,
    val bestillingsDato: LocalDate
)


