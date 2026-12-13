-- Run on an isolated candidate using a new session with independently supplied evidence.
-- A match compares executed GTIDs only. It neither proves the source is fenced nor promotes the candidate.
SELECT CASE
    WHEN COALESCE(TRIM(@candidate_uuid), '') = '' OR COALESCE(TRIM(@source_gtids), '') = ''
        THEN 'MISSING_EVIDENCE'
    WHEN @@GLOBAL.server_uuid <> @candidate_uuid THEN 'WRONG_CANDIDATE'
    WHEN NOT (@@GLOBAL.read_only AND @@GLOBAL.super_read_only) THEN 'NOT_FENCED_FOR_INSPECTION'
    WHEN @@GLOBAL.gtid_mode <> 'ON' THEN 'GTID_DISABLED'
    WHEN NOT GTID_SUBSET(@source_gtids, @@GLOBAL.gtid_executed) THEN 'MISSING_TRANSACTIONS'
    WHEN NOT GTID_SUBSET(@@GLOBAL.gtid_executed, @source_gtids) THEN 'EXTRA_TRANSACTIONS'
    ELSE 'MATCHED_CHECKPOINT'
END AS checkpoint_result;
