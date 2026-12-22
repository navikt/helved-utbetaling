ALTER TABLE kjent_dobbeltutbetaling
    ADD COLUMN sak_id TEXT NOT NULL DEFAULT '',
    ADD COLUMN fagsystem TEXT NOT NULL DEFAULT '';

ALTER TABLE kjent_dobbeltutbetaling
    DROP CONSTRAINT kjent_dobbeltutbetaling_pkey,
    ADD PRIMARY KEY (sak_id, fagsystem, behandling_id, klassekode, fom, tom);
