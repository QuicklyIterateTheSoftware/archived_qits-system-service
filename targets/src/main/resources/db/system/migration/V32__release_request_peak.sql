-- qits-4016: the peak release memory of each release request whose work volume was purged, kept
-- after the volume row goes. A target is given as many requests at once as its release memory
-- holds of a high percentile of the newest of these, so one heavy live request does not move it.
create table release_request_peak (
    owner_app           text        not null,
    work_key            text        not null,
    target_id           uuid        not null,
    peak_release_memory integer     not null,
    purged_at           timestamptz not null,
    primary key (owner_app, work_key)
);

create index release_request_peak_purged_at on release_request_peak (purged_at desc);
