-- Found by the load test (loadtest/labelling.js). Leasing a task excludes the items this labeller
-- has already submitted or skipped. assignments_done_idx covers SUBMITTED only, so that
-- anti-join had no index and read every assignment in the table, in every project, two or three
-- times per request: the cost grew with the platform's whole history, and under load the
-- database spent its CPU on it. With this index it reads just this labeller's finished work in
-- this project.
CREATE INDEX assignments_finished_idx ON assignments (labeller_id, project_id, item_id)
    WHERE status IN ('SUBMITTED', 'RELEASED');
