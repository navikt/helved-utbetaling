CREATE TABLE audit_task_approval (
    task_repository TEXT NOT NULL,
    task_number BIGINT NOT NULL,
    queued_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    sent_at TIMESTAMPTZ,
    PRIMARY KEY (task_repository, task_number)
);
