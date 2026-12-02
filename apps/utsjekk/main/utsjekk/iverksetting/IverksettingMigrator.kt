@file:UseSerializers(libs.kotlinx.UUIDSerializer::class)
package utsjekk.iverksetting

import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import kotlinx.coroutines.withContext
import libs.jdbc.concurrency.CoroutineDatasource
import libs.jdbc.concurrency.transaction
import libs.kafka.KafkaProducer
import libs.utils.appLog
import libs.utils.secureLog
import models.*
import models.BehandlingId
import models.UtbetalingId
import models.Utbetalingsperiode

@Serializable
data class MigrationRequest(
    val sakId: String
)

class IverksettingMigrator(
    val iverksettingService: IverksettingService,
    val utbetalingProducer: KafkaProducer<String, Utbetaling>,
    private val jdbcCtx: CoroutineDatasource,
) {
    /**
     * Idempotent: a sak is migrated at most once. Mark and send happen in one transaction,
     * so a failed send rolls back the mark and the request can be retried.
     */
    suspend fun migrate(fs: models.kontrakter.Fagsystem, req: MigrationRequest) {
        withContext(jdbcCtx) {
            transaction {
                val utbetalinger = mapUtbetalinger(fs, req)
                if (!IverksettingDao.markMigrated(SakId(req.sakId), fs)) {
                    appLog.info("sak ${req.sakId} for $fs er allerede migrert")
                    return@transaction
                }
                utbetalinger.forEach { utbetaling ->
                    val key = utbetaling.uid.id.toString()
                    utbetalingProducer.send(key, utbetaling, mapOf("migrated" to req.toString()))
                }
            }
        }
    }

    suspend fun mapUtbetalinger(fs: models.kontrakter.Fagsystem, req: MigrationRequest): List<Utbetaling> {
        if (fs !in listOf( models.kontrakter.Fagsystem.TILTAKSPENGER)) {
            notImplemented("kan ikke migrere $fs enda")
        }
        return withContext(jdbcCtx) {
            transaction {
                val iverksetting = iverksettingService.hentSisteMottatte(SakId(req.sakId), fs)
                    ?: notFound("iverksetting for (sak=${req.sakId} fagsystem=$fs)")
                val sisteIverksettingResultat = try {
                    IverksettingService.hent(iverksetting)
                } catch (e: Exception) {
                    secureLog.error("iverksettingsresultat for (sak=${req.sakId} fagsystem=$fs)", e)
                    notFound("iverksettingsresultat for (sak=${req.sakId} fagsystem=$fs)")
                }
                if (sisteIverksettingResultat.oppdragResultat?.oppdragStatus !in listOf(
                        OppdragStatus.KVITTERT_OK,
                        OppdragStatus.OK_UTEN_UTBETALING
                    )
                ) {
                    locked("iverksetting for (sak=${req.sakId} fagsystem=$fs)")
                }

                val andelerByKlassekode = sisteIverksettingResultat
                    .tilkjentYtelseForUtbetaling
                    .lagAndelData()
                    .groupBy { it.stønadsdata.tilKjedenøkkel() }
                    .mapValues { andel -> andel.value.sortedBy { it.fom } }

                val sisteAndeler = sisteIverksettingResultat
                    .tilkjentYtelseForUtbetaling
                    ?.sisteAndelPerKjede
                    ?.mapValues { it.value.tilAndelData() }
                    ?: badRequest("Fant ikke siste andeler for (sak=${req.sakId} fagsystem=$fs)")

                // Fully terminated chains are absent from the active andeler, but still needed for later changes.
                val opphørteUtbetalinger = sisteAndeler
                    .filterKeys { it !in andelerByKlassekode }
                    .map { (kjedenøkkel, andelData) ->
                        appLog.info("forsøker å migrere ${kjedenøkkel.klassifiseringskode}} uten andeler")
                        val kjedenøkkel = kjedenøkkel as? KjedenøkkelMeldeplikt ?: unprocessable("forventet meldekortId")
                        utbetaling(
                            meldeperiode = kjedenøkkel.meldekortId,
                            iverksetting = iverksetting,
                            andeler = emptyList(),
                            sisteAndel = andelData,
                            klassekode = kjedenøkkel.klassifiseringskode,
                            fagsystem = Fagsystem.from(fs.kode),
                            betalendeEnhet = andelData.stønadsdata.betalendeEnhet(),
                            action = Action.DELETE,
                        )
                    }
                val aktiveUtbetalinger = andelerByKlassekode.map { (kjedenøkkel, andeler) ->
                    appLog.info("forsøker å migrere $kjedenøkkel}")
                    val kjedenøkkel = kjedenøkkel as? KjedenøkkelMeldeplikt ?: unprocessable("forventet meldekortId")
                    utbetaling(
                        meldeperiode = kjedenøkkel.meldekortId,
                        iverksetting = iverksetting,
                        andeler = andeler,
                        sisteAndel = sisteAndeler[kjedenøkkel]
                            ?: badRequest("Fant ikke siste andeler for (sak=${req.sakId} fagsystem=$fs) kjedenøkkel=$kjedenøkkel"),
                        klassekode = kjedenøkkel.klassifiseringskode,
                        fagsystem = Fagsystem.from(fs.kode),
                        betalendeEnhet = andeler.last().stønadsdata.betalendeEnhet(),
                        action = Action.CREATE,
                    )
                }
                aktiveUtbetalinger + opphørteUtbetalinger
            }
        }
    }

    private fun Stønadsdata.betalendeEnhet(): NavEnhet? {
        return when (this) {
            is StønadsdataTiltakspenger -> NavEnhet(this.brukersNavKontor.enhet)
            else -> null
        }
    }

    private fun utbetaling(
        meldeperiode: String,
        iverksetting: Iverksetting,
        andeler: List<AndelData>,
        sisteAndel: AndelData,
        klassekode: String,
        fagsystem: Fagsystem,
        betalendeEnhet: NavEnhet?,
        action: Action,
    ): Utbetaling = Utbetaling(
        dryrun = false,
        originalKey = iverksetting.behandlingId.id,
        fagsystem = fagsystem,
        uid = uid(iverksetting.sakId.id, meldeperiode, Stønadstype.fraKode(klassekode), fagsystem),
        action = action,
        førsteUtbetalingPåSak = false,
        sakId = models.SakId(iverksetting.sakId.id),
        behandlingId = BehandlingId(iverksetting.behandlingId.id),
        lastPeriodeId = PeriodeId("${iverksetting.sakId.id}#${sisteAndel.periodeId}"),
        personident = Personident(iverksetting.personident),
        vedtakstidspunkt = iverksetting.vedtak.vedtakstidspunkt,
        stønad = Stønadstype.fraKode(klassekode),
        beslutterId = Navident(iverksetting.vedtak.beslutterId),
        saksbehandlerId = Navident(iverksetting.vedtak.saksbehandlerId),
        periodetype = Periodetype.UKEDAG,
        avvent = null,
        perioder = andeler.map { Utbetalingsperiode(it.fom, it.tom, it.beløp.toUInt(), betalendeEnhet) },
    )
}

fun uid(sakId: String, meldeperiode: String, stønad: Stønadstype, fagsystem: Fagsystem): UtbetalingId {
    return UtbetalingId(
        uuid2(
            sakId = models.SakId(sakId),
            fagsystem = fagsystem,
            meldeperiode = meldeperiode,
            stønad = stønad
        )
    )
}
