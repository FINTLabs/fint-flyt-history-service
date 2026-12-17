CREATE INDEX CONCURRENTLY event_dispatched_source_application_timestamp_index
    ON event (source_application_id, timestamp)
    WHERE name = 'instance-dispatched';
