-- Classify review outcomes, failure categories and degradation reasons (#1372).
-- Nullable columns stay retrocompatible with older replicas during rolling deploys.

ALTER TABLE reviewsession ADD COLUMN failurecategory character varying(64);
ALTER TABLE reviewsession ADD COLUMN degradedreasons character varying(255);
