-- qits-3958: a target's CPUs as its runner reports them (node.cpuCount, node.cpuLoad1). Release
-- work waits while every core is busy; null (a runner before it) never holds work back.
alter table target add column cpu_count integer;
alter table target add column cpu_load double precision;
