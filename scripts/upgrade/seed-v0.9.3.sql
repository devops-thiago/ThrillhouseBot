-- Rows an installation of v0.9.3 or v0.10.0 has (schema version 5), in every table it created and
-- with a value in every column. Ids stay below 50 and each sequence is moved to 51, where the
-- first start of a bot that wrote them leaves it, so a new row of the next release cannot collide.
-- Installation, repository and login are the ones fake-github.mjs answers with.

INSERT INTO reviewsession (id, public_id, repository, installationid, repositoryid, prnumber, prtitle,
    commitsha, "timestamp", model, inputtokens, outputtokens, cost, pricingmissing, durationms,
    failedmodelcalls, criticalfindings, highfindings, mediumfindings, lowfindings, status, errormessage,
    airesponsejson)
VALUES
  (1, '6f1f7a0e-0000-4000-8000-000000000001', 'upgrade-user/app', 424242, 737373, 101, 'Add retry to the uploader — ação',
   '1111111111111111111111111111111111111111', now() - interval '3 days', 'deepseek-chat', 41250, 1875, 0.0063, false, 48211,
   1, 0, 1, 0, 2, 'completed', NULL,
   '{"findings":[{"risk":"high","confidence":"high","file":"src/Uploader.java","line":42,"title":"Retry repeats a non-idempotent POST","description":"The loop sends the same POST again after a timeout.","suggestion_old":"client.post(body);","suggestion_new":"client.post(body, key);"}],"previous_findings_status":[],"summary":{"overall_risk":"high","critical":0,"high":1,"medium":0,"low":2,"recommendation":"request_changes"},"closed_earlier_round":[]}'),
  (2, '6f1f7a0e-0000-4000-8000-000000000002', 'upgrade-user/app', 424242, 737373, 102, 'Bump the parser',
   '2222222222222222222222222222222222222222', now() - interval '2 days', 'a-model-with-no-price', 900, 60, 0, true, 7300,
   3, 0, 0, 0, 0, 'failed', 'The model provider did not answer in time', NULL),
  -- Cut off by the shutdown of the old release: the next start has to close it.
  (3, '6f1f7a0e-0000-4000-8000-000000000003', 'upgrade-user/app', 424242, 737373, 103, 'Split the config loader',
   '3333333333333333333333333333333333333333', now() - interval '1 hour', 'deepseek-chat', 1200, 0, 0.000168, false, 0,
   0, 0, 0, 0, 0, 'in_progress', NULL, NULL),
  -- From before v0.9.0 and never matched to a repository: no ids, and hidden from every reader.
  (4, NULL, 'upgrade-user/gone', NULL, NULL, 7, 'Old review',
   '4444444444444444444444444444444444444444', now() - interval '200 days', 'deepseek-chat', 10, 10, 0.0000042, false, 900,
   0, 0, 0, 1, 0, 'completed', NULL, '{"findings":[],"previous_findings_status":[]}');

INSERT INTO pausedpr (id, repository, installationid, repositoryid, prnumber) VALUES
  (1, 'upgrade-user/app', 424242, 737373, 102),
  -- From before v0.9.0: a pause with no ids is still honored by its name.
  (2, 'upgrade-user/app', NULL, NULL, 104);

INSERT INTO finding_feedback (id, repository, installationid, repositoryid, prnumber, findingindex,
    githubcommentid, githubreactionid, reactorlogin, signal, source, createdat) VALUES
  (1, 'upgrade-user/app', 424242, 737373, 101, 1, 9001, 5001, 'upgrade-user', 'useful', 'reaction', now() - interval '3 days'),
  (2, 'upgrade-user/app', 424242, 737373, 101, NULL, 9002, NULL, 'reviewer', 'not_useful', 'reply_heuristic', now() - interval '2 days');

INSERT INTO review_learning (id, repository, installationid, repositoryid, kind, path, findingtitle,
    findingrisk, text, author, sourceprnumber, sourceurl, dedupkey, active, createdat, retractedat, retractedby) VALUES
  (1, 'upgrade-user/app', 424242, 737373, 'decline', 'src/Uploader.java', 'Retry repeats a non-idempotent POST', 'high',
   'The endpoint is idempotent by request id.', 'upgrade-user', 101, 'https://github.com/upgrade-user/app/pull/101#discussion_r9001',
   'b7c0a6de-0000-3000-8000-000000000001', true, now() - interval '3 days', NULL, NULL),
  (2, 'upgrade-user/app', 424242, 737373, 'convention', NULL, NULL, NULL,
   'Tests use the real clock only in the scheduler package.', 'upgrade-user', 102, 'https://github.com/upgrade-user/app/pull/102#issuecomment-77',
   'b7c0a6de-0000-3000-8000-000000000002', false, now() - interval '2 days', now() - interval '1 day', 'reviewer');

INSERT INTO finding_state (id, installationid, repositoryid, repository, prnumber, findingkey, file, line, risk,
    confidence, title, anchor, anchorside, anchormatched, blobsha, status, raisedhead, statushead, threadid,
    threadhead, prclosedat, updatedat) VALUES
  (1, 424242, 737373, 'upgrade-user/app', 101, '0a1b2c3d', 'src/Uploader.java', 42, 'high', 'high',
   'Retry repeats a non-idempotent POST', E'for (var i = 0; i < 3; i++) {\n  client.post(body);\n}', 'RIGHT', true,
   'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa', 'open', '1111111111111111111111111111111111111111',
   '1111111111111111111111111111111111111111', 9001, '1111111111111111111111111111111111111111', NULL, now()),
  -- Closed and still inside FINDINGS_RETENTION (30 days), so the sweep at the start keeps it.
  (2, 424242, 737373, 'upgrade-user/app', 100, '4e5f6a7b', 'src/Old.java', 7, 'low', 'medium',
   'Unused import', 'import java.util.Set;', 'LEFT', false,
   'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb', 'resolved', '5555555555555555555555555555555555555555',
   '6666666666666666666666666666666666666666', 9000, '5555555555555555555555555555555555555555',
   now() - interval '5 days', now() - interval '5 days');

INSERT INTO webhook_delivery (deliveryid, seenat, expiresat) VALUES
  ('0d6c5e00-0000-11f0-8000-000000000001', now() - interval '1 hour', now() + interval '23 hours');

SELECT setval(name, 51) FROM unnest(ARRAY['reviewsession_seq', 'pausedpr_seq', 'finding_feedback_seq',
    'review_learning_seq', 'finding_state_seq']) AS name;
