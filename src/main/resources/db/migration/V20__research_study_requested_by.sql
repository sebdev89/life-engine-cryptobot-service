-- V20 — CRYPTO-30: who ran each study. The user id of the verified token, not the e-mail: this table is append-only, so
-- personal data written here could never be removed.
--
-- Studies older than this keep NULL: nothing recorded who ran them, and they are not filled in by hand. NOT VALID keeps
-- those rows and still makes the database refuse a new study without an author.
ALTER TABLE research_study ADD COLUMN requested_by UUID;
ALTER TABLE research_study ADD CONSTRAINT research_study_requested_by_required CHECK (requested_by IS NOT NULL) NOT VALID;
