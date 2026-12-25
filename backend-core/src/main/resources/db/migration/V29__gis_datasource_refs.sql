-- Never persist database connection parameters in the job or event stream.
ALTER TABLE ai_gis_job ADD COLUMN datasource_refs JSONB NOT NULL DEFAULT '[]'
    CHECK (jsonb_typeof(datasource_refs) = 'array');
