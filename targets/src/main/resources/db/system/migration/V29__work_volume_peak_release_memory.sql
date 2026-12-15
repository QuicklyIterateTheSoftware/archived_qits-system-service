-- qits-3950: the most release memory one lease of a request held at once. While the request runs,
-- that much of its target is kept for its next step.
alter table work_volume add column peak_release_memory integer not null default 0;
