-- Who replayed a dead letter: the operator's ledger username, or 'admin-token' for the shared secret.
-- Earlier replays predate operator sign-in and stay NULL.
ALTER TABLE dead_letter_replays ADD COLUMN replayed_by VARCHAR(100);
