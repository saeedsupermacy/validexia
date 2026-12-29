-- V44 (M3.55, finding F-08): bind webhook idempotency to the signed payload.
-- A reused svix-id carrying a different event type or payload digest is a
-- conflict, never a silent duplicate. Delivery metadata supports replay
-- forensics without storing payloads or secrets.

ALTER TABLE public.webhook_events
    ADD COLUMN payload_sha256 text,
    ADD COLUMN svix_timestamp timestamptz,
    ADD COLUMN delivery_count integer NOT NULL DEFAULT 1,
    ADD COLUMN last_delivery_at timestamptz NOT NULL DEFAULT now();

ALTER TABLE public.webhook_events
    ADD CONSTRAINT webhook_events_svix_id_bounded
        CHECK (char_length(svix_id) BETWEEN 1 AND 255),
    ADD CONSTRAINT webhook_events_event_type_bounded
        CHECK (char_length(event_type) BETWEEN 1 AND 128),
    ADD CONSTRAINT webhook_events_payload_digest_shape
        CHECK (payload_sha256 IS NULL OR payload_sha256 ~ '^[0-9a-f]{64}$'),
    ADD CONSTRAINT webhook_events_delivery_count_positive
        CHECK (delivery_count >= 1),
    ADD CONSTRAINT webhook_events_outcome_known
        CHECK (outcome IS NULL OR outcome IN ('applied', 'ignored', 'failed'));

CREATE INDEX webhook_events_received_at_idx
    ON public.webhook_events (received_at);

DROP FUNCTION public.record_webhook_event(text, text);

CREATE FUNCTION public.record_webhook_event(
    p_svix_id text,
    p_event_type text,
    p_payload_sha256 text,
    p_svix_timestamp timestamptz)
RETURNS text
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    existing public.webhook_events%ROWTYPE;
BEGIN
    IF p_svix_id IS NULL OR char_length(p_svix_id) NOT BETWEEN 1 AND 255
       OR p_event_type IS NULL OR char_length(p_event_type) NOT BETWEEN 1 AND 128
       OR p_payload_sha256 IS NULL OR p_payload_sha256 !~ '^[0-9a-f]{64}$'
       OR p_svix_timestamp IS NULL THEN
        RAISE EXCEPTION 'invalid webhook event metadata' USING ERRCODE = '22023';
    END IF;

    INSERT INTO public.webhook_events
        (svix_id, event_type, payload_sha256, svix_timestamp)
    VALUES (p_svix_id, p_event_type, p_payload_sha256, p_svix_timestamp)
    ON CONFLICT (svix_id) DO NOTHING;
    IF FOUND THEN
        RETURN 'first';
    END IF;

    SELECT * INTO existing
    FROM public.webhook_events
    WHERE svix_id = p_svix_id
    FOR UPDATE;

    IF existing.event_type <> p_event_type
       OR (existing.payload_sha256 IS NOT NULL
           AND existing.payload_sha256 <> p_payload_sha256) THEN
        RETURN 'conflict';
    END IF;

    UPDATE public.webhook_events
    SET delivery_count = delivery_count + 1,
        last_delivery_at = pg_catalog.now(),
        payload_sha256 = COALESCE(payload_sha256, p_payload_sha256),
        svix_timestamp = COALESCE(svix_timestamp, p_svix_timestamp)
    WHERE svix_id = p_svix_id;
    RETURN 'duplicate';
END $$;
REVOKE ALL ON FUNCTION public.record_webhook_event(text, text, text, timestamptz) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.record_webhook_event(text, text, text, timestamptz)
    TO validexia_app;
ALTER FUNCTION public.record_webhook_event(text, text, text, timestamptz)
    OWNER TO validexia_directory_owner;

-- Bounded retention: at most 10,000 webhook rows per purge invocation.
-- The 30-day window is far beyond the 5-minute signature tolerance and
-- provider redelivery horizon; predicates remain hard-coded.
CREATE OR REPLACE FUNCTION public.purge_expired_security_rows()
RETURNS void
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
    DELETE FROM public.revoked_sessions WHERE expires_at < pg_catalog.now();
    DELETE FROM public.webhook_events
    WHERE svix_id IN (
        SELECT svix_id FROM public.webhook_events
        WHERE received_at < pg_catalog.now() - interval '30 days'
        ORDER BY received_at
        LIMIT 10000)
$$;
REVOKE ALL ON FUNCTION public.purge_expired_security_rows() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.purge_expired_security_rows() TO validexia_app;
ALTER FUNCTION public.purge_expired_security_rows() OWNER TO validexia_directory_owner;
