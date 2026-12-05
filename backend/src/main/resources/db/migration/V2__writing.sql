-- Writing events from Teaz (EventWrites).

-- The account may add and change events in it (DAV:current-user-privilege-set).
ALTER TABLE calendar ADD COLUMN writable boolean NOT NULL DEFAULT true;

-- Teaz can change it: a single event (no recurrence, no invitation) with a UID
-- usable in a URL. See Ics.editable().
ALTER TABLE calendar_object ADD COLUMN editable boolean NOT NULL DEFAULT false;

-- Neither is known for what's stored: the next sync of each account compares
-- and fetches everything again (no sync token, no ETag to match).
UPDATE calendar SET sync_token = NULL;
UPDATE calendar_object SET etag = NULL;
