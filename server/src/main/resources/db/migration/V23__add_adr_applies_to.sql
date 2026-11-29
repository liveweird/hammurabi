-- "Applies to and enforcement" (1.4.0, `.claude/docs/adr-model.md`): the optional scope of an ADR and how it is enforced.
-- All three are JSON-bearing TEXT (the `lenses.filters` precedent: never queried, only round-tripped; there is no jsonb column in this
-- schema): `scope_query` is Toadie query text, `enforcement` is null or one complete document, `overrides` a list (empty by default).
-- An existing ADR gets NULL, NULL and '[]': an ADR without a scope is an ordinary ADR.
ALTER TABLE adrs
    ADD COLUMN scope_query TEXT,
    ADD COLUMN enforcement TEXT,
    ADD COLUMN overrides TEXT NOT NULL DEFAULT '[]';
