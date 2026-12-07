CREATE INDEX CONCURRENTLY event_archive_case_number_index
    ON event (split_part(archive_instance_id, '-[', 1))
    WHERE archive_instance_id IS NOT NULL;
