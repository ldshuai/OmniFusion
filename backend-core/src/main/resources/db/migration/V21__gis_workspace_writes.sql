-- V17 backfilled workspace references. Preserve legacy IDs and their FKs for historical rows.
-- Require a valid workspace for new writes without rejecting unmapped historical data.
ALTER TABLE gis_drawing
    ALTER COLUMN ontology_id DROP NOT NULL,
    ADD CONSTRAINT gis_drawing_workspace_required CHECK (workspace_id IS NOT NULL) NOT VALID;
ALTER TABLE gis_watch_group
    ALTER COLUMN ontology_id DROP NOT NULL,
    ADD CONSTRAINT gis_watch_group_workspace_required CHECK (workspace_id IS NOT NULL) NOT VALID;
ALTER TABLE gis_scenario
    ALTER COLUMN ontology_id DROP NOT NULL,
    ADD CONSTRAINT gis_scenario_workspace_required CHECK (workspace_id IS NOT NULL) NOT VALID;
ALTER TABLE gis_alert_model
    ALTER COLUMN ontology_id DROP NOT NULL,
    ADD CONSTRAINT gis_alert_model_workspace_required CHECK (workspace_id IS NOT NULL) NOT VALID;
ALTER TABLE gis_alert_event
    ALTER COLUMN ontology_id DROP NOT NULL,
    ADD CONSTRAINT gis_alert_event_workspace_required CHECK (workspace_id IS NOT NULL) NOT VALID;
