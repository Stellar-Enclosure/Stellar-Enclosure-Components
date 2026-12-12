ALTER TABLE egon_cola_outbox_message
    ADD COLUMN org_id bigint NOT NULL DEFAULT 0,
    ADD COLUMN dept_id bigint NOT NULL DEFAULT 0;

ALTER TABLE egon_cola_outbox_queue_member
    ADD COLUMN org_id bigint NOT NULL DEFAULT 0,
    ADD COLUMN dept_id bigint NOT NULL DEFAULT 0;

ALTER TABLE egon_cola_outbox_queue_lease
    ADD COLUMN org_id bigint NOT NULL DEFAULT 0,
    ADD COLUMN dept_id bigint NOT NULL DEFAULT 0;
