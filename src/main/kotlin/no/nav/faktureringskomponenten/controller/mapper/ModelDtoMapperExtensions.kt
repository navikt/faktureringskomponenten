package no.nav.faktureringskomponenten.controller.mapper

import no.nav.faktureringskomponenten.controller.dto.*
import no.nav.faktureringskomponenten.domain.models.*
import no.nav.faktureringskomponenten.service.FakturaDto
import no.nav.faktureringskomponenten.service.FakturamottakerDto
import no.nav.faktureringskomponenten.service.FakturaserieDto
import no.nav.faktureringskomponenten.service.mappers.FakturaBestiltDtoMapper
import ulid.ULID
import java.time.LocalDateTime
import java.time.ZoneId

fun Fakturaserie.tilFakturaserieResponseDto(inkluderFodselsnummer: Boolean = true): FakturaserieResponseDto {
    return FakturaserieResponseDto(
        fakturaserieReferanse = this.referanse,
        fakturaGjelderInnbetalingstype = this.fakturaGjelderInnbetalingstype,
        fodselsnummer = if (inkluderFodselsnummer) this.fodselsnummer else "",
        fullmektig = this.fullmektig?.tilDto(inkluderFodselsnummer),
        referanseBruker = this.referanseBruker,
        referanseNAV = this.referanseNAV,
        startdato = this.startdato,
        sluttdato = this.sluttdato,
        status = this.status,
        intervall = this.intervall,
        opprettetTidspunkt = LocalDateTime.ofInstant(this.opprettetTidspunkt, ZoneId.systemDefault()),
        faktura = this.faktura.map { it.tilResponseDto(this) },
    )
}

val FakturaserieRequestDto.tilFakturaserieDto: FakturaserieDto
    get() = FakturaserieDto(
        fakturaserieReferanse = ULID.randomULID(),
        fodselsnummer = this.fodselsnummer,
        fullmektig = this.fullmektig?.tilFullmektig,
        referanseBruker = this.referanseBruker,
        referanseNAV = this.referanseNAV,
        fakturaGjelderInnbetalingstype = this.fakturaGjelderInnbetalingstype,
        intervall = this.intervall,
        perioder = this.perioder.tilFakturaseriePeriodeList
    )

val FakturaRequestDto.tilFakturaRequest: FakturaDto
    get() = FakturaDto(
        referanse = ULID.randomULID(),
        tidligereFakturaserieReferanse = this.fakturaserieReferanse,
        fodselsnummer = this.fodselsnummer,
        fullmektig = this.fullmektig?.tilFullmektig,
        referanseBruker = this.referanseBruker,
        referanseNAV = this.referanseNAV,
        fakturaGjelderInnbetalingstype = this.fakturaGjelderInnbetalingstype,
        belop = this.belop,
        startDato = this.startDato,
        sluttDato = this.sluttDato,
        beskrivelse = this.beskrivelse
    )

val List<FakturaseriePeriodeDto>.tilFakturaseriePeriodeList: List<FakturaseriePeriode>
    get() = map {
        FakturaseriePeriode(
            enhetsprisPerManed = it.enhetsprisPerManed,
            startDato = it.startDato,
            sluttDato = it.sluttDato,
            beskrivelse = it.beskrivelse
        )
    }

private fun Fullmektig.tilDto(inkluderFodselsnummer: Boolean): FullmektigDto =
    FullmektigDto(
        fodselsnummer = if (inkluderFodselsnummer) this.fodselsnummer else null,
        organisasjonsnummer = this.organisasjonsnummer,
    )

private val FullmektigDto.tilFullmektig: Fullmektig
    get() = Fullmektig(
        fodselsnummer = this.fodselsnummer,
        organisasjonsnummer = this.organisasjonsnummer,
    )

private fun Faktura.tilResponseDto(fakturaserie: Fakturaserie): FakturaResponseDto =
    FakturaResponseDto(
        fakturaReferanse = this.referanseNr,
        datoBestilt = this.datoBestilt,
        sistOppdatert = LocalDateTime.ofInstant(this.endretTidspunkt, ZoneId.systemDefault()),
        status = this.status,
        fakturaLinje = this.fakturaLinje.map { it.tilResponseDto },
        periodeFra = this.getPeriodeFra(),
        periodeTil = this.getPeriodeTil(),
        eksternFakturaStatus = this.eksternFakturaStatus.map { it.tilResponseDto },
        eksternFakturaNummer = this.eksternFakturaNummer,
        erKreditnota = this.erKreditnota,
        // Ikke-bestilte fakturaer får teksten de vil bli sendt med. Bestilte fakturaer uten lagret
        // beskrivelse ble bestilt før feltet fantes, og da vet vi ikke sikkert hva OEBS fikk.
        beskrivelse = this.beskrivelse
            ?: if (this.status == FakturaStatus.OPPRETTET) FakturaBestiltDtoMapper().utledBeskrivelse(this, fakturaserie) else null
    )

private val EksternFakturaStatus.tilResponseDto: FakturaTilbakemeldingResponseDto
    get() = FakturaTilbakemeldingResponseDto(
        dato = this.dato,
        status = this.status,
        fakturaBelop = this.fakturaBelop,
        ubetaltBelop = this.ubetaltBelop,
        feilmelding = this.feilMelding,
    )


private val FakturaLinje.tilResponseDto: FakturaLinjeResponseDto
    get() = FakturaLinjeResponseDto(
        periodeFra = this.periodeFra,
        periodeTil = this.periodeTil,
        beskrivelse = this.beskrivelse,
        belop = this.belop,
        antall = this.antall,
        enhetsprisPerManed = this.enhetsprisPerManed
    )

val FakturamottakerRequestDto.tilFakturamottakerDto: FakturamottakerDto
    get() = FakturamottakerDto(
        fullmektig = this.fullmektig?.tilFullmektig,
    )
