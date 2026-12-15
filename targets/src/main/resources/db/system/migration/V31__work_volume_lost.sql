-- qits-3962: a release work volume whose target has been offline past
-- qits.system.targets.offline-grace is lost. Its row says so (lost_at, lost_detail) until its owner
-- purges it and holds a new one on an online target. The volume itself stays on the offline node
-- as a lost_work_volume row: the node's estate carries it as a purge when its runner returns, and
-- the row goes once the runner no longer reports the volume.
alter table work_volume add column lost_at timestamptz;
alter table work_volume add column lost_detail text;

create table lost_work_volume (
    target_id   uuid not null references target (id) on delete cascade,
    volume_name text not null,
    owner_app   text not null,
    work_key    text not null,
    lost_at     timestamptz not null,
    primary key (target_id, volume_name)
);
