WITH latest AS (
    SELECT DISTINCT ON (record_key)
        sak_id,
        record_value
    FROM saker
    WHERE fagsystem = 'DAGPENGER'
      AND system_time_ms < (
          EXTRACT(EPOCH FROM
              TIMESTAMPTZ '2026-12-01 12:00:00+01'
          ) * 1000
      )::bigint
    ORDER BY record_key, record_offset DESC
)
SELECT
    sak_id,
    COALESCE(
        (
            SELECT jsonb_agg(uid ORDER BY uid)
            FROM jsonb_array_elements_text(
                record_value::jsonb
            ) AS elements(uid)
        ),
        '[]'::jsonb
    ) AS uids
FROM latest
WHERE record_value IS NOT NULL
  AND record_value::jsonb <> 'null'::jsonb
ORDER BY sak_id;
