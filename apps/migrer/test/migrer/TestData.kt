package migrer

import models.*
import java.time.LocalDate
import java.time.LocalDateTime

object TestData {
    const val MELDEPERIODE = "2025-08-01/2025-08-14"

    fun dag(
        meldeperiode: String = MELDEPERIODE,
        beløp: UInt = 500u,
        type: Utbetalingstype = Utbetalingstype.Dagpenger
    ) = DpUtbetalingsdag(
        meldeperiode = meldeperiode,
        dato = LocalDate.of(2025, 8, 4),
        sats = 500u,
        utbetaltBeløp = beløp,
        utbetalingstype = type
    )

    fun dp(sakId: String = "123", dager: List<DpUtbetalingsdag> = listOf(dag())) = DpUtbetaling(
        sakId = sakId,
        behandlingId = "behandling-1",
        ident = "12345678910",
        utbetalinger = dager,
        vedtakstidspunktet = LocalDateTime.of(2025, 8, 15, 12, 0),
        saksbehandler = "dagpenger",
        beslutter = "dagpenger"
    )

    fun utbetaling(sakId: String = "123", dag: DpUtbetalingsdag = dag()): Utbetaling =
        DpDto.splitToDomain("original-key", dp(sakId, listOf(dag)), null).single().copy(
            uid = oldDpUId(sakId, dag.meldeperiode, dag.stønadstype())
        )
}
