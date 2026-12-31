-- What v0.11.0 added (schema version 9), on top of the rows of seed-v0.9.3.sql: a value in each new
-- column, and a row in each new table. The sessions and tickets end after the test, so the sweep of
-- expired ones keeps them.

UPDATE reviewsession SET startedby = 'event', degradedreasons = 'verifier_failed_open,summary_degraded' WHERE id = 1;
UPDATE reviewsession SET startedby = 'command', failurecategory = 'provider_unavailable' WHERE id = 2;
-- Review 3 is the one the shutdown cut off; review 4 is from before v0.9.0 and has none of these.
UPDATE reviewsession SET startedby = 'event' WHERE id = 3;

-- Set by review 1. The round of finding 2 is not known, as on a row from before v0.11.0.
UPDATE finding_state SET statusround = 1 WHERE id = 1;

-- The bot encrypts the token and the session id. These two are fixed placeholder text instead, which
-- no key opens: the test checks that the rows are kept, not that the login still works.
INSERT INTO dashboard_session (sessionhash, login, accesstoken, avatarurl, displayname, createdat, expiresat) VALUES
  (repeat('a1', 32), 'upgrade-user', 'c2VlZGVkLCBub3QgYSB0b2tlbg==', 'https://github.com/upgrade-user.png', 'Upgrade User — ação',
   now() - interval '1 hour', now() + interval '7 hours');

INSERT INTO dashboard_socket_ticket (tickethash, sessionid, expiresat) VALUES
  (repeat('b2', 32), 'c2VlZGVkLCBub3QgYSBzZXNzaW9u', now() + interval '1 hour');
