ALTER TABLE screening ADD COLUMN booking_readiness_published boolean NOT NULL DEFAULT false;

CREATE INDEX screening_pending_booking_readiness_idx ON screening (closes_at, screening_id)
    WHERE opened AND NOT booking_readiness_published;
