-- The review round that last set a finding's status (#1437): its reviewsession id, in the order the
-- rounds ran, so a close whose write was lost can be told from a finding raised again after it. A
-- commit cannot tell the two apart: one head is reviewed more than once, and a force-push brings an
-- old one back. Null on rows written before this column, whose order is not known; the next review
-- of the pull request fills it on the rows it finds open.

ALTER TABLE finding_state ADD COLUMN statusround bigint;
