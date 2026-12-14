-- Rows for a database at V23 (107 is WITHDRAWN and 108 a soft-deleted ACTIVE one, the V24 corner cases): the "Applies to" scope (V23's columns) on ADRs in different states, so V24's backfill has something to judge.
UPDATE adrs SET scope_query = 'kind=Component', enforcement = 'WARN' WHERE id IN (100, 102, 103, 106, 107, 108);
UPDATE adrs SET overrides = '[{"identifier":"orders","enforcement":"NONE"}]' WHERE id = 100;
