-- What started a review: an event, a command, or the bot itself after a restart interrupted an
-- earlier one (#1879). It keeps a re-run from being run again when it is interrupted too, and lets
-- the re-run of a review someone asked for keep passing the trigger filters.
-- Null on the rows written before this version. Nothing else depends on the script's number.

ALTER TABLE reviewsession ADD COLUMN startedby character varying(16);
