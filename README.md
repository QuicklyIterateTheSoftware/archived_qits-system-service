# qits-platform-system

The base system panels: the machine the platform runs on, the swarm it forms, and a terminal into
either. It exists so that looking at the host stops meaning `ssh`.

One PLATFORM service — one instance per machine, not one per environment — serving its own Angular
client at `/` on its own host, `system.<env>.<domain>`, with its API at `/system/api` and its health
at `/system/q/health/ready`. The machine surface keeps its `/system` segment, so the client's same-origin calls and its terminal socket dial are unchanged by the move.

It is private (`exposure: private`, qits-2742): callers reach it through the WireGuard gateway
(qits-gateway) or the qits-private overlay. A new target that has no tunnel yet runs its install line as in
[Installing a target without a tunnel](#installing-a-target-without-a-tunnel).

## What it does

| Question | Where the answer comes from |
|---|---|
| what is this machine | `docker info`, `docker system df` |
| what is this swarm | `docker node ls/inspect`, `service ls/inspect/ps`, `config ls/inspect`, `secret ls`/`inspect --format` (+ `service ls -q`/`inspect --format` for usage) |
| what is on this node | `docker ps -a`, `container inspect`, `logs --tail`, `image ls`, `volume ls`, `network ls` |
| a live view of the host | a `glances` container on a pseudo-terminal this service owns |
| a shell in a container | `docker exec -it <id> <shell>` on the same kind of terminal |

Every answer about the host is read from the docker daemon at the moment it is asked: no cache and
no schema for those, and a restart loses nothing of them except the live terminals, which it is
meant to lose. The one store is the execution targets' (below).

## What it does NOT do

- **No writes — except the `targets` module's.** No scale, no restart, no rm, no config or secret
  create: the docker surface is read plus a shell. The one exception, recorded in the wrapper's
  `qits-system-plan.md` ("Execution targets (qits-1481)"), is the targets module's own rows and the
  control it sends its runners (see "Execution targets").
- **No secret values.** Swarm does not return them to anybody, including a manager. Config data IS
  shown, decoded — that is what a config is for. A secret's row names the services that use it
  (`usedBy`, qits-2350), read from the service specs with a `--format` template printing only each
  service's name and secret references. The secret and config list rows are one `secret inspect` /
  `config inspect --format` over the ids `ls` printed (qits-2487), so their `createdAt`/`updatedAt`
  are RFC 3339 instants rather than the `ls` formatter's "2 months ago"; a secret's document holds
  no value to print, and the config row template never asks for a config's data.
- **No environment values.** A service's and a container's environment is shown as KEYS only. That
  is where a platform service's injected database password and idp client secret live.
- **One node.** The node this service runs on. A node-scoped read for any other answers
  `409 {"code":"NODE_REMOTE"}` rather than an empty list, because "nothing is there" and "I cannot
  see over there" are different facts. Swarm-level reads are cluster-wide, because a manager
  genuinely knows them.

## The socket

**This service holds the host's docker socket** — the third holder on the platform, after
qits-containers and qits-deployments. It is a deliberate, recorded grant in qits-bootstrap-cli's
extras block for this app:

    mounts[0]=bind:/var/run/docker.sock:/var/run/docker.sock
    groups[0]=${DOCKER_GID}
    mounts[1]=volume:qits-platform-system-config:/work/config
    env.DOCKER_CONFIG=/work/config

Both halves of the first grant are needed: the image runs as uid 1001 and the socket is
`root:docker 0660`, so without the group the CLI is present and every call is a permission denial.
The config volume is where the CLI writes and where the registry + mirror credential lives — the
registry and the mirror grant no anonymous reads, so the glances pull needs one.

**The credential is moving to this service's own idp client (qits-879).** `idp:client` in
`.config/qits/deployments.yml` has qits-deployments provision `dev-qits-system` and inject
`QITS_RESOURCE_IDP_CLIENT_ID`/`_SECRET`; at boot `startup/DockerCredentialWriter` writes
`/tmp/qits-docker/config.json` (0600) with a Basic entry for the mirror host of
`glances.image-repo` and its `registry.` sibling, before the boot sweep pulls glances. Docker
children get `DOCKER_CONFIG=/tmp/qits-docker` only when that file exists, so the mounted
`/work/config` above keeps working for an older spec or a rollback until it is retired.

The same `idp:client` resource also backs a second consumer: the named OIDC client `qits`
(`quarkus.oidc-client.qits` in `application.properties`, qits-428), which mints this service's own
`qits:system` bearer by client credentials for whatever here reads it by name through
`OidcClients` — qits-eventstream's calls to qits-events first, its telemetry later — off under
`%dev` and `%test` and pacted against qits-idp (`IdpConsumerPactTest`'s `MINT` row, run through the
real client by `IdpTokenMintPactTest`).

With no socket the service still starts, serves its client, and answers 503 on every read. That is
the honest behaviour: an unreachable daemon is a runtime condition to report, not a container that
should refuse to come up.

## Modules

    system/    the domain: the docker call boundary (on qits-containers-driver), the parsers, the
               PTY subsystem
    targets/   the execution targets (qits-1481): their store, doors, allocator and runner socket
    service/   the deployable: JAX-RS routes, the terminal WebSocket, the boot sweep

`system/` is a library jar with no JAX-RS in it. `service/` is `<packaging>quarkus</packaging>`. It
serves no UI: its pages are in qits-landing-app.

## The two docker output shapes

Everything about the parsers follows from this, so it is worth knowing before reading them:

- `docker <thing> ls --format '{{json .}}'` prints **one JSON object per line** — the CLI's own
  columns, already humanised (`"Status":"Up 4 hours (healthy)"`, `"Size":"325MB"`). Not an array.
- `docker <thing> inspect <ref>` prints **a JSON array** of the daemon's own documents — nested,
  complete, machine-shaped (`State.StartedAt` as RFC-3339).

Both are used deliberately: a list wants the humanised columns, a detail wants the real fields. A
parser written against the wrong one gets nulls and nothing notices. The swarm configs and secrets
lists are the exception (qits-2487): their only dates are timestamps the `ls` formatter prints as an
age, so they ask `ls` for the ids alone and print each row with an `inspect --format` template — one
JSON object per line again, but the daemon's fields. The suite's fixtures under
`system/src/test/resources/fixtures` are real captures of both.

Two consequences worth knowing:

- **Labels from a list column are lossy.** They arrive comma-joined and a value may contain a comma
  (a real one: `maintainer=Red Hat, Inc.`). Container labels therefore come from `inspect` only, as
  do configs' and secrets' (their rows are inspect's); the platform's volumes and networks are parsed
  from the column, because the platform's label values carry no commas.
- **Sizes are rendered text**, and the CLI offers no way to get the numbers. `HumanSize` reads them
  back (decimal, the way go-units renders them) so the client can draw a bar; the original string
  travels beside the number.

## Terminals

A terminal is a REST resource that a WebSocket attaches to. Splitting the two is what lets the
client list what is running before it connects, reconnect by address after a reload, and end a
session from a list without opening it.

    POST   /system/api/terminals   {"kind":"GLANCES"} | {"kind":"EXEC","container":"…","shell":"sh"}
    GET    /system/api/terminals   GET/DELETE /system/api/terminals/{id}
    WS     /system/api/terminals/{id}

- **GLANCES is find-or-create.** There is one host, so a second request for its monitor answers 200
  with the live one rather than 201 with a second.
- **EXEC resolves first.** The reference is validated, then handed to
  `docker container inspect --format '{{.Id}}|{{.State.Running}}|{{.Name}}'`. Unknown is 404,
  stopped is 409, unreachable is 503 — and the exec command line carries the canonical 64-hex id the
  daemon printed, never the caller's string.
- **The PTY is real**: `ForeignPty` over libc through `java.lang.foreign`, and the child opens the
  slave device itself under `setsid --ctty`. That shape is a fix, not a style — see
  `terminal/TerminalProcesses`, which carries the incident it came from.
- **Lifecycle**: the linger window (60s) is armed at creation and re-armed on the last detach; a
  DELETE ends it now. On the LAST detach of a glances session the window is 3s instead, so leaving
  the Overview stops the host monitor a few seconds later — long enough to carry it across a reload,
  short enough that nobody watches an abandoned container. Ending a glances session also
  `docker rm -f`s its container, because `--rm` fires on container exit and killing the attached CLI
  is not that. A boot sweep removes what a previous life left behind, filtered on the owner label so
  two platforms on one daemon do not reap each other.

Wire protocol (the platform's existing one, so one xterm client works everywhere): the client sends
`{"type":"data","data":"…"}` and `{"type":"resize","cols":N,"rows":M}`; the server sends raw PTY
text. On exit the server writes `[terminal exited (code N)]` and closes **1000**, which means final.
Any other close code means reconnect — and a reconnect gets the scrollback replayed.

Only `qits:admin` may open a socket. Every REST route also accepts `qits:system`, because reading
the host's shape is something a machine may do; holding a shell on the platform host is not.
`qits:admin-agent` — an ADMIN workspace's own commissioned agent — is admitted everywhere
`qits:admin` is, including the socket (qits-628 follow-up), and `qits:desk-admin` — the delivery
desk's administrator — beside it (epic qits-1621; no refusal is recorded for this service).

## Execution targets

The machines a `qits-system-runner` (components/qits-system/qits-system-runner-daemon) holds a docker
socket on, each with a number of typed slots — CI, WORKSPACE, DESK, AGENT — that qits-ci, qits-workspaces,
qits-projects and qits-agents lease, and release memory that qits-release leases (RELEASE, below). This service decides which lease runs where (`SlotAllocator`) and pushes each
runner its whole desired `estate`; the runner answers with an `inventory`.

**RELEASE is counted in MB, not slots** (qits-3371, epic qits-3367). A target offers release memory
in MB (`PATCH releaseMemory`, column `max_release_memory`; none by default; 1 MB is docker's `m`,
1048576 bytes). A RELEASE lease names `releaseMemory`, the MB it takes, and fits while the MB its
target's RELEASE leases take plus its own are at most the offer, whatever the number of leases: a 4000
MB lease on an 8000 MB target leaves 4000. RELEASE takes no slot and has no reservation, maximum or
sign-in; it goes to the available target with the most free release MB. The offer is held back from
the target's memory capacity like the node reserve (`TargetAllocation.capacityOf`), so the other
types never use it; a RELEASE lease with MB is charged to the offer only, never to the memory
conjunct, so nothing is charged twice. Its container limit is set to `<MB>m`. The offer is the one
budget for all release work there (qits-3950): a RELEASE lease of 0 MB, a request container or a
preparer with no command running, runs under `release.idle-memory` (128m) and holds that of the
offer; its owner grows it for each command (`PUT /leases/{id}/memory`) and gives it back after.
Asks on one target are granted oldest first; one larger than the whole offer is refused.
An IMAGE_BUILD lease takes MB from the same offer, and its build runs in the target's one shared
buildkitd, so it is also held by the builder (qits-3886): it fits only while the target's other
occupying IMAGE_BUILD leases' MB plus its own stay within `builderMemoryBytes` in MB — the target's
release memory since qits-3957, so a 40000 MB target runs six 6000 MB builds at once — or no image
build runs there (one larger than the builder runs alone); a runner that reports no builder holds
nothing back. One that names no `releaseMemory`, or 0, takes `release.image-build-memory` (4000).
Every RELEASE lease names a `workKey`, its release request's volume, which pins it to that volume's
target. A release request holds its volume before any lease (`PUT /work-volumes/{workKey}`): the
row is made on the available target with the most free release MB, the estate's `workVolumes` names
it so the runner makes it, it outlives every lease that mounts it, and the owner's purge removes it.
An offer above the memory less the reserve is 400 `RELEASE_MEMORY_EXCEEDS_MEMORY`. A target that
offers release memory keeps its git and artifacts node mirrors (qits-3377): a release step has no
token, so it reads dependencies only through the artifacts mirror and fetches repositories through
the git mirror first. The patch that starts offering it turns both on (commissioning the mirror's
client if none is held), and a patch that turns either off while release memory is offered, or
offers it with either turned off, is 409 `RELEASE_NEEDS_MIRRORS`. A row that already offered release
memory without them is not changed by a patch that names neither. A RELEASE lease may name the
repository it is for, `repository: {projectId, name}`, only of its own project (403
`REPOSITORY_NOT_IN_PROJECT`, qits-3545); the estate carries it, and the runner mounts that
repository's objects from the node git mirror read-only at
`/qits-node-git/<projectId>/<name>.git/objects` when the mirror holds it. Offer release
memory only on a target whose runner runs RELEASE leases (qits-3372): an older runner refuses an
estate that names RELEASE. The work key of a RELEASE lease and of a held volume starts with `rel-`
(`rel-<request>`, 400 `NOT_A_RELEASE_WORK_KEY` otherwise, qits-3408), and the ack names the release
step images' prefix (`slot-images.release`). An exited step's lease, its end and its
`TargetLeaseChanged` carry `exitCode` and `oomKilled`, so a step that failed reads apart from one the
OOM killer stopped.

A reservation holds slots for one type. It is not a limit: a type may use more than its reservation
while shared (unreserved) slots are free, so `ci 3/1` is valid when 2 shared slots were free.
A maximum (qits-1813, optional per type, null by default) is the limit: a type at its maximum is
granted nothing more on that target, however many shared slots are free. A patch's `maximums`
merges like `reservations` — a member left out keeps its value, an explicit `null` clears it (no
ceiling), and `0` is a ceiling (that type never runs there), never a clear. A maximum below its
type's reservation is 409 `MAXIMUM_BELOW_RESERVATION`; one above the total is harmless.
A patch that carries reservations or maximums is also held to the target's memory once it has
reported it (qits-2581): a maximum that could never be reached even alone, or reservations that
could not all be honoured at once, is 400 `SLOTS_EXCEED_MEMORY`, whose message names the limit
(`target workstation holds at most 3 CI lease(s) of 6 GiB (29.2 GiB less the 8 GiB builder), not
6`). It uses placement's figures (`SlotAllocator.settingsRefusal`): a type never granted there is
priced at nothing and not checked, an unset maximum is not checked, and a target that has not
reported its memory is held to its slots alone.

Memory is one more conjunct (qits-2362), beside the slots and never instead of them. A target that
reports its memory (`memoryMaxBytes`, the node's root `memory.max`, and `memoryTotalBytes`, its
`/proc/meminfo` MemTotal) has a lease capacity of the smaller of the two less its node memory
reserve — its own when an operator set one (below), else `qits.system.targets.node-memory-reserve`
(default `2g`); a figure it does not report is skipped, so
localhost and the workstation, whose root `memory.max` is `max`, are sized by their MemTotal; every lease is charged its
`spec.limits.memory` (docker units, binary multiples; `memorySwap` is not charged, and a lease with no
memory limit is charged 0 — every owner sets one today). A lease fits only when the charges of the
target's GRANTED, RUNNING and ENDING leases, plus what the other types' unused reservations would need
(each priced at the memory limit of that type's most recently granted lease there), plus its own
charge stay within the capacity. That middle term is ignored when the reservations are ignored as
slots (`Σ r > T`). A target that reports no memory is held to its slots alone. A lease some target's slots would take but
no target's memory can hold waits with `no target has memory for a 6g WORKSPACE lease`.

Reservations the memory cannot meet are honoured in priority order, CI first (qits-2515), never
dropped whole. Starting from the capacity less the builder (below) when the target takes CI, each type
in turn — CI, then WORKSPACE, then DESK, then AGENT — is honoured as many of its reservations as the memory left
holds at its price (`h[u] = min(r[u], ⌊A / charge(u)⌋)`, all of them for a type priced at 0), and
those are taken off before the next type; the middle term then counts only the honoured reservations
a type does not use. Reservations the memory can meet are honoured whole, and nothing changes. Until
qits-2515 they were ignored in memory once their sum exceeded the capacity, which let a workspace take
ws-proof's only lease-sized memory and starved CI for hours.

The consequence on ws-proof (16 GiB reported, so 14 GiB of capacity; an 8 GiB builder; ci 2 and
workspace 1 at 6g): 14 − 8 = 6 GiB honours ci 1 and workspace 0, so it always keeps one 6g CI lease
(0 + 8 + 6 = 14) and takes no workspace (0 + 6 held for CI + 8 + 6 = 20 > 14), whichever was queued
first. At 32 GiB the same reservations are honoured whole (ci 2, workspace 1), and a workspace fits
while committed + 12 + 8 + 6 ≤ 32 — two of them, not three.

The builder is charged on a target that takes CI (qits-2503). An image build a CI lease sends to the
target's shared buildkitd runs in the builder's cgroup, outside the lease's own `limits.memory`; the
runner starts that buildkitd under `--memory` = the target's release memory, which the ack names as
`builderMemory` (qits-3957), else `BUILDER_CONCURRENT_BUILDS × 8 GiB` (8 GiB: the 6g heap of
qits-projects-service's native build plus room around it). Release memory is one budget, already held
back from the capacity and charged by the MB to each image build, so only the part of the builder's
cap beyond it is charged to the other leases (`TargetAllocation.builderChargeOf`); a changed release
memory re-acks the runner, whose builder follows it. A raised cap reaches a builder that
CI leases are still using in place (`docker update --memory`), not only at its next replacement, so
the figure placement charges is the one the builder runs under. The runner reports the cap
in its inventory as `builderMemoryBytes`, stored as `builder_memory_bytes` and shown in the target's
`memory`. A target takes CI when CI is reserved there (`reservations.ci > 0`), a CI lease occupies it
(GRANTED, RUNNING or ENDING), or the lease being placed is CI — the same test the `buildkit` health
check counts by — and only then is the builder's cap added to the committed charges, once: the rule
is committed + the other types' unused reservations + builder + the lease's own charge ≤ capacity. A
workspace-, desk- or agent-only target never starts the builder and is not charged it, and a runner too old
to report the cap (null) is charged nothing for it. The builder comes off the capacity before any
reservation is honoured (qits-2515): it is fixed overhead, not a reservation. The
`node-memory-reserve` (2g) is what the node's own processes keep — the kernel, docker, the runner —
and no longer stands in for the builder.

A target may carry its own node memory reserve (qits-2844), which replaces the global one for it
alone. The global 2g is sized for a node that runs only leases; target `localhost` is the platform
host itself (16 GiB), where the platform's swarm services run beside the leases, uncapped (about
6.3 GB of JVM committed memory alone), and nothing in the global reserve covers them. Sized at
16 − 2 = 14 GiB it was granted a 4g desk and a 4g agent and swapped; with a 10g reserve of its own it
is sized at 6 GiB and holds one of them. `PATCH /system/api/targets/{id}` with `nodeMemoryReserve` sets
it — a docker size (plain bytes, or b/k/m/g in any case, binary multiples) or a whole number of bytes,
stored as `node_memory_reserve_bytes`; an explicit `null` clears it back to the global, an absent
member leaves it, anything else is 400. A reserve is the operator's statement about the node and is
never refused for the slots it leaves; a patch that also carries reservations or maximums is judged
(`SLOTS_EXCEED_MEMORY`) against the reserve it results in. The target's `memory.nodeMemoryReserveBytes`
shows the reserve in effect, its own or the global.

Image-building CI leases are capped at the builder's width plus one (qits-2568). qits-ci asks for a
CI lease with `builds: true` when the run's pipeline has a `build: true` step, and the runner reports
its build gate's width (the builds qits-ci-daemon's gate lets onto the buildkitd at once: as many
8 GiB builds as the builder's cap holds since qits-3957, at most `BUILDER_CONCURRENT_BUILDS` when set) as `builderConcurrentBuilds`, stored as `builder_concurrent_builds` and shown in
the target's `memory`. A lease that builds is granted on a target only while fewer than width + 1 of
its GRANTED, RUNNING and ENDING leases build: one past the width keeps the builder fed, and a lease
beyond that would only wait at the gate holding its whole charge. A lease that builds nothing is
never held by it, so the memory goes to the short runs instead. A capped lease waits with `no target
has builder room for an image-building CI lease` (or, pinned, the target and its builder named); a
runner too old to report the width (null) caps nothing.

**The slots total follows the memory** (qits-2940). The runner's `hello` carries
`QITS_SYSTEM_RUNNER_SLOTS`, fixed at install, and it was once the whole story: the workstation said 6
where its memory holds three 6g CI leases beside its builder, ws-proof 8 where it holds five. Now
`slotsTotal` — what placement, the runner's `ack`, the warm images and the `slots` health check all
read — is the EFFECTIVE total of three figures, shown in the target's `slots`: `setting` (an
operator's ceiling, the patch's `slots`: 0..1024 sets it, an explicit `null` clears it, absent leaves
it), `byMemory` (the most leases of one type the memory holds: the capacity above, less the builder
for CI or for every type once CI is reserved, over the type's last charge there, else the estate's
newest; the largest over the types the target may take, those whose maximum is unset or above 0;
null without memory or without any price) and `reported` (the hello's). It is the smaller of
`setting` and `byMemory` where either is known, else `reported`; `slots.source` says which —
`SETTING`, `MEMORY` or `REPORTED`. It is recalculated on a hello, on a memory report that moved
`memoryMaxBytes`, `memoryTotalBytes` or `builderMemoryBytes`, on a patch of the slots, reservations,
maximums or reserve, at every boot (the global reserve moves only on a deploy), and by `POST
/system/api/targets/{id}/slots/recalculate`; a total that moved is acked to the serving runner at
once, with its estate, and an allocation pass follows. A patch judges `RESERVATIONS_EXCEED_TOTAL` and
`SLOTS_EXCEED_MEMORY` against the total it results in; a memory report that drops it below the
reservations is never refused — the `slots` health check reports it, naming the `source`.

What that costs, counted rather than lost: ws-proof (16 GiB, so 14 GiB of capacity, CI reserved 2)
holds one 6g lease beside its 8 GiB builder (6 + 8 = 14), not two — a CI lease, since qits-2515; the workstation (31.2 GiB, so
29.2 GiB of capacity) goes from four concurrent 6g leases to three once it takes CI (4 × 6 + 8 = 32 >
29.2). That is the builder's memory counted, which those leases' image builds were using all along
outside their caps — not a regression.

**A target may keep a node mirror** (qits-3003). The patch's `gitMirror: true` commissions a
`node-mirror` client at qits-idp (context the target's id; qits-idp grants it `qits:agent`, no project
claim, no Git refs) and keeps it on the row; `false` clears it and gives it back, and so does deleting
the target. Every `ack` then carries `nodeMirror` — `{git: true, image, clientId, clientSecret,
tokenUrl, githostUrl, eventsUrl, projectsUrl}` while the option is on, else `{git: false}`. The
image is `registry.qits.<domain>/qits/qits-mirror-node` at the pinned
`eu.wohlben.qits:qits-mirror-node-image`'s `MirrorNodeImage.VERSION` (qits-3010: root pom
`qits.mirror-node-image.version`, moved by the maintenance bump), unless a deployment overrides it with
`qits.system.targets.node-mirror-image`. A moved option re-acks the
serving runner at once, which starts or stops the mirror and the routing of its leases' git reads
without a reinstall. The secret is stored because qits-idp answers it once and every ack must repeat
it; it is in no view, log line or event. The target's `gitMirror` says whether it is on.
`TargetCommissionReconcile` reaps a `node-mirror` client no row names.

**A node mirror can cache artifacts too** (qits-3004). The patch's `artifactsMirror: true` has the
same mirror container keep a read-through cache of qits-artifacts' registry and qits-mirror, and the
runner routes its leases' maven, npm and go reads through it while it is healthy (V20,
`target.artifacts_mirror`). The two options share ONE `node-mirror` client: the first of `gitMirror`
and `artifactsMirror` to turn on commissions it, the row keeps it while either is on, and it is given
back only when both are off (or the target is deleted); `TargetCommissionReconcile` keeps reaping
only a client no row names. The `ack`'s `nodeMirror` is the full object whenever either option is on
— `{git, artifacts: true, image, clientId, clientSecret, tokenUrl, githostUrl, eventsUrl,
projectsUrl, registryUrl, mirrorUrl}`, `registryUrl` `https://registry.qits.<domain>` and
`mirrorUrl` `https://mirror.qits.<domain>` from `TargetAddresses` — and `artifacts`, `registryUrl`
and `mirrorUrl` are left out while artifacts is off, so a git-only object keeps its spelling. An
artifacts-only target is `{git: false, artifacts: true, …}`. A moved option re-acks the serving runner,
logged with who set it. The target's `artifactsMirror` says whether it is on.
With artifacts on, the object also carries `goModulePrefix` (qits-3357): `qits.<domain>`, the
platform's Go module prefix, the value qits-artifacts holds as
`qits.artifacts.go.internal-module-prefix`. qits-system has no setting of its own for it and
composes it in `TargetAddresses` from the same domain as the addresses. The runner passes it to the
mirror, which then answers hosted Go lookups for any other module itself, without asking the
platform. A runner before it ignores the key.

**A node mirror can cache container images too** (qits-3005). The patch's `imageMirror: true` has the
same mirror container keep a pull-through cache of qits-artifacts' registry and qits-mirror's image
mirror, which the node's builder (buildkitd) lists first among its registry mirrors while it is on,
the current entries kept as fallback (V21, `target.image_mirror`). Only reads go through it: image
pushes still go straight to the registry. The lease images dockerd already caches on the node are
left alone. It shares the ONE `node-mirror` client with the other two: the first option on commissions
it, the row keeps it while any is on, and it is given back only when all three are off (or the target
is deleted). The `ack`'s `nodeMirror` then carries `images: true` and `imageMirrorUrl`
(`https://mirror.qits.<domain>`), and `registryUrl` is shared: it is sent while artifacts OR images is
on. `images` and `imageMirrorUrl` are left out while images is off, so every object before them keeps
its spelling; an images-only target is `{git: false, images: true, …, registryUrl, imageMirrorUrl}`.
A moved option re-acks the serving runner, logged with who set it. The target's `imageMirror` says
whether it is on.

**A node mirror cache can be reset on demand** (qits-3021). Turning the option off never deletes the
mirror's cache (its state volume on the node); `POST /system/api/targets/{id}/node-mirror/reset`
with `{"mirror": "git"}` does, whether the option is on or off — to free the disk after turning it
off, or to make a broken or stale cache clone afresh. Same roles as the patch; 202 with the target,
400 `UNKNOWN_MIRROR` for any other option, 404 for no target. A reset is pulled, not pushed, since
the node may be offline: it raises the row's `node_mirror_git_reset_generation` (V19, with
`node_mirror_git_reset_at`), the serving runner is re-acked at once, and every `ack` carries
`nodeMirrorResets: {git: <generation>}` (left out while it is 0). The runner resets when it sees a
generation newer than the one it applied — it sends its leases' git reads to githost, removes the
mirror container and its state volume, records the generation in its own state directory, and with
the option on starts the mirror again from a fresh clone; the routing volume stays. The target's
`mirrorResets.git` is `{generation, requestedAt}`; the runner's `nodeMirror` health check reports
`resets.git`, the generation it applied, so asked and applied compare. `{"mirror": "artifacts"}`
(qits-3004) resets the artifacts cache the same way: `node_mirror_artifacts_reset_generation` (V20,
with `node_mirror_artifacts_reset_at`), `nodeMirrorResets.artifacts` in every ack while it is above 0
(`git` then rides along at its own generation, 0 included), `mirrorResets.artifacts` in the view; the
runner drops the mirror container and its artifacts volume. `{"mirror": "images"}` (qits-3005)
resets the image cache likewise: `node_mirror_images_reset_generation` (V21, with
`node_mirror_images_reset_at`), `nodeMirrorResets.images` in every ack while it is above 0,
`mirrorResets.images` in the view; the runner drops the mirror container and its images volume
only. Each option's generation is its own: a reset of one never moves another's. `UNKNOWN_MIRROR`
names all three options. `qits targets reset-mirror` asks it from the CLI.

    POST   /system/api/targets                       declare one; answers its install line, once
    GET    /system/api/targets[/{id}[/health]]       slots, reservations, maximums, used, login, ...
    PATCH  /system/api/targets/{id}                  description, reservations, maximums,
                                                     nodeMemoryReserve, slots, gitMirror,
                                                     artifactsMirror, imageMirror (409
                                                     RESERVATIONS_EXCEED_TOTAL, MAXIMUM_BELOW_RESERVATION;
                                                     400 SLOTS_EXCEED_MEMORY; 502 IDP_REFUSED)
    POST   /system/api/targets/{id}/node-mirror/reset    resetTargetNodeMirror {mirror: git|artifacts|images}:
                                                     202, the runner drops the cache at its next
                                                     ack (400 UNKNOWN_MIRROR)
    POST   /system/api/targets/{id}/slots/recalculate    recalculateTargetSlots: the total now
    DELETE /system/api/targets/{id}                  409 TARGET_BUSY while a lease is live; else Retire
    POST   /system/api/targets/{id}/registration-token | greenlight | healthcheck | login-check
    POST   /system/api/targets/{id}/sign-ins        {harness: claude|kimi}: 202 STARTING; the runner logs in
    GET    /system/api/targets/{id}/sign-ins/{sid}  poll: AWAITING_CODE/AWAITING_BROWSER carry url, userCode
    POST   /system/api/targets/{id}/sign-ins/{sid}/code   {code}: relayed to the runner's login
    DELETE /system/api/targets/{id}/sign-ins/{sid}  CANCELLED; admin, admin-agent and desk-admin only, all four
    GET    /system/api/targets/install.sh            the toolkit's InstallScript
    POST   /system/api/targets/{id}/register         operationId registerTarget; the runner's client
    POST   /system/api/leases                        operationId createLease; 201 QUEUED
    GET    /system/api/leases[/{id}]                 listLeases / getLease; a service sees its own; no ENDED without state=ENDED
    PUT    /system/api/leases/{id}/spec              replaceLeaseSpec: a roll
    DELETE /system/api/leases/{id}[?reason=]         endLease: ENDING, then ENDED; operators end any
    PUT    /system/api/work-volumes/{workKey}?targetId=&force=
                                                     holdWorkVolume: a RELEASE tenant's, no lease; 201, or 200 when held
    DELETE /system/api/work-volumes/{workKey}        purgeWorkVolume: the caller's own; 202
    GET    /system/api/work-volumes?ownerApp=&targetId=   listWorkVolumes: operators, every owner's
    DELETE /system/api/work-volumes/{ownerApp}/{workKey}  purgeWorkVolumeAsOperator: any owner's; audited
    GET    /system/api/targets/{id}/docker/containers[/{name}]   ps -a / inspect (secrets ***)
    GET    /system/api/targets/{id}/docker/containers/{name}/logs?tail=&since=   text/plain
    POST   /system/api/targets/{id}/docker/containers/{name}/exec    {argv, timeoutSeconds}
    POST   /system/api/targets/{id}/docker/containers/{name}/stop    docker stop -t 10
    DELETE /system/api/targets/{id}/docker/containers/{name}         docker rm -f
    GET    /system/api/targets/{id}/docker/volumes[/{name}]          volume ls / inspect (with Size)
    GET    /system/api/targets/{id}/docker/disk-usage                docker system df: {types: [...]}
    GET    /system/api/targets/{id}/docker/volume-sizes              own volumes' sizes: {volumes: [...]}
    GET    /system/api/targets/{id}/docker/audit?limit=100           target_audit rows, newest first
    GET    /system/api/leases/{id}/logs?tail=&since=                 a lease's own container log
    GET    /system/api/leases/{id}/log-page?cursor=|after=           leaseLogPage: a RELEASE step's log,
                                                     one page of at most 1 MiB; its owner, operators
    PUT    /system/api/leases/{id}/memory {memoryMb}     resizeLeaseMemory: a RELEASE lease's MB in place
                                                     (qits-3601); shrink at once, grow when there is
                                                     room, the lease RUNNING meanwhile; its owner
    POST   /system/api/leases/{id}/execs {argv|script, env, workdir, workKey, key}   startLeaseExec,
                                                     201; a key the lease holds already: that
                                                     command, 200, nothing started
    GET    /system/api/leases/{id}/execs[/{execId}]   listLeaseExecs / getLeaseExec: states from the runner;
                                                     ?key= answers only the command of that start key
                                                     (qits-3545), none or one
    POST   /system/api/leases/{id}/execs/{execId}/cancel        cancelLeaseExec: TERM, KILL 10 s later
    GET    /system/api/leases/{id}/execs/{execId}/log-page?cursor=   leaseExecLogPage: byte cursor,
                                                     256 KiB, secrets ***; writes its owner, reads
                                                     its owner and operators
    PUT|GET|DELETE /system/api/release-preparer {spec}   the standing release preparer on every
                                                     target that offers release memory (qits-3601)
    WS     /system/targets/socket                    qits:target-runner; sub is target.client_id

- **The owner of a lease is the caller**: its bearer's client id without `<environment>-`, checked
  against `qits.system.targets.tenants.<app>=<TYPE>` (qits-ci CI, qits-workspaces and
  qits-workspaces-goservice WORKSPACE, qits-projects and qits-projects-goservice DESK, qits-agents AGENT, qits-release RELEASE). Anyone else is 403; another type is 403 `SLOT_TYPE_NOT_YOURS`.
- **A slot runs only its type's images** (`qits.system.targets.slot-images.<type>`, 400
  `IMAGE_NOT_ALLOWED`), never as root, and never with a policy-owned env key (`HOME`,
  `CLAUDE_CONFIG_DIR`, `BUILDKIT_HOST`; 400 `ENV_KEY_NOT_ALLOWED`).
- **A WORKSPACE, DESK or AGENT lease waits on a target nobody signed in** — `detail` names the command:
  `qits targets sign-in --target <name>`, which signs in through the sign-in doors below, as the
  Targets page does. `loginCommand`/`kimiLoginCommand` are the manual fallback, run on the node:
  rendered from the volume the runner reported, once its `loginState` arrived on the current
  connection.
- **A sign-in runs on the target** (qits-1593): the runner runs the harness's own login in its
  credential volume and reports `signInProgress`; this service holds it in memory, relays the code,
  expires it after 10 minutes (EXPIRED, `signInCancel`) and keeps a settled one readable ~15. 409
  `TARGET_UNAVAILABLE`, `SIGN_IN_RUNNING` (one per target and harness), `SIGN_IN_NOT_AWAITING_CODE`;
  404 `SIGN_IN_NOT_FOUND`. The code is never logged. `claude` reads PRESENT only once the volume
  also holds Claude Code's first-run keys (the runner merges them in), so PRESENT means an agent
  launch starts without a setup screen.
- **Ending a lease**: its owner (`qits:system`, 403 `NOT_YOUR_LEASE` on another's) or an operator
  (`qits:admin`, `qits:admin-agent`, `qits:desk-admin`; an operator role wins over `qits:system`),
  who ends any lease. QUEUED or targetless is ENDED at once, and so is EXITED or FAILED (qits-1813):
  its slot was freed when it stopped and may be granted again, so it must not occupy one a second
  time; the estate drops it and the runner removes the container. GRANTED or RUNNING is ENDING until
  the runner reports the container gone — or ENDED at once when its target holds no connection,
  since no runner is there to report it (qits-2227); a runner that comes back removes it. An operator's end of an ENDING lease is ENDED
  at once — the stuck-lease door — and a lease an operator moves carries `detail = "ended by
  <principal>[: <reason>]"`. Every operator call, a refused one too, is a `target_audit` row
  (`LEASE_END`; outcome ENDED, ENDING, NOOP or NOT_FOUND).
- **Purging a work volume** (`control/WorkVolumes`): its owner purges its own (`DELETE
  /work-volumes/{workKey}`, `qits:system`); an operator (`qits:admin`, `qits:admin-agent`,
  `qits:desk-admin`) lists every volume (`GET /work-volumes`, ordered by owner then work key,
  `?ownerApp=` and `?targetId=` filtering) and purges any owner's (`DELETE
  /work-volumes/{ownerApp}/{workKey}`, qits-3212); `qits:agent` or `qits:system` alone opens neither
  operator door. A purge marks the row (`purgeRequestedAt`), the target's estate carries it in
  `purges`, and the row goes once the runner's inventory no longer lists the volume. Either purge is
  404 for no such volume and 409 `WORK_VOLUME_IN_USE` while a lease of that work is GRANTED, RUNNING,
  EXITED, FAILED or ENDING. A QUEUED lease does not hold it: it waits with `detail = "its work volume
  is being purged"` until the row is reaped, then is placed afresh, its new volume wherever it lands.
  Every operator purge, a refused one too, is a `target_audit` row (`WORK_VOLUME_PURGE`, resource the
  volume's name, `args {ownerApp, workKey}`, outcome PURGE_REQUESTED, NOOP, NOT_FOUND or
  WORK_VOLUME_IN_USE). There is no re-pin door: a purge is the un-pin. A volume on an offline target
  stays purge-marked until its runner reports again; for a dead target, deleting the target
  (`Targets.delete` drops its `work_volume` rows) remains the way out.
- **ENDING has a deadline** (`control/LeaseEndingDeadline`): past `ending_since +
  qits.system.leases.ending-deadline` (PT10M) its target's estate is sent once more; past that nudge
  `+ ending-grace` (PT2M) — or at the deadline, when the target is not connected — it is ENDED with
  `detail = "ENDING deadline passed: the runner on <target> never reported the container gone (since
  <ending_since>)"`, announced, and audited as `LEASE_ENDING_DEADLINE` by `qits-system`.
  When the lease was nudged and its target is still connected, the runner has stopped acting on
  its estate: the target is quarantined first (`its runner did not act on its estate: lease <id>
  stayed ENDING past the deadline`), its GRANTED leases are queued again, and only then is the lease
  ENDED, so the pass that follows cannot grant the freed slot back to it (qits-1829). A health check
  that passes reinstates it. Only the connection the nudge went to can have ignored it (qits-2944):
  a target that dropped after the nudge and dialled again is nudged again, with a grace of its own,
  rather than quarantined; one with no connection at the grace has the lease ENDED and nothing
  quarantined, and the runner that comes back removes the container.
- **A silent runner socket is dropped** (qits-2944): a connection that has sent no frame (a runner
  heartbeats every 10 s) for `qits.system.targets.silence-limit` (PT1M) is taken out of the
  registry — the target is disconnected, `TargetConnectionChanged{connected: false}` is announced,
  and the reconnect grace and absent deadline run from then — and closed `1008 SILENT`; a live
  runner dials again. A machine that goes to sleep sends no FIN, so its socket otherwise stayed open
  here until TCP gave up (the workstation, 2026-11-30: about 16 minutes), long enough for an end of
  its lease to go ENDING and for the ENDING deadline to quarantine it. Checked every
  `silence-check-interval` (15s).
- **A GRANTED lease on a target that is gone goes back to QUEUED** (qits-1829, same sweep): no open
  connection for `qits.system.targets.reconnect-grace` (counted from this process's start for a
  target it has not seen) and no work key — a work volume pins its lease to its target, so that one
  is left to the absent deadline below. `target_id` and `granted_at` are cleared, `detail = "target <name> went away
  before it started the lease (granted <grantedAt>); queued again"`, announced, and audited as
  `LEASE_REQUEUED` by `qits-system`. RUNNING, EXITED, FAILED and ENDING leases are left alone.
- **A target offline past `qits.system.targets.offline-grace` (PT3M) gives up its release work**
  (qits-3962, `control/OfflineTargets`, every `offline-check-interval`, 30s): each release work
  volume it holds is lost (`work_volume.lost_at`, `lost_detail`; V30), so a hold or a lease of that
  work answers 409 `WORK_VOLUME_LOST`, and the owner's purge deletes the row at once and its next hold
  lands on an online target. Every live lease of that work (QUEUED too) and every RELEASE or
  IMAGE_BUILD lease on the target but its preparer is ENDED (`detail = "lost: target <name> offline
  since <instant>"`, `LEASE_LOST`), and every RUNNING command of that work FAILED. The volume on the
  node is a `lost_work_volume` row: the node's estate carries it in `purges`, so its returning runner
  removes it (and the ENDED leases' containers, which no estate lists), and the row goes once the
  runner no longer reports it. A volume name is derived from the work key and the target, so a hold
  of that work skips a target that still has its lost row (else the returning runner would purge
  the new volume as the lost one), and `purges` never names a volume a live row holds. Nothing is
  placed there while it is offline: only a connected target is available. CI, WORKSPACE, DESK and AGENT leases are left to the absent deadline.
- **A target gone past `qits.system.leases.absent-deadline` (PT30M) has its leases settled**
  (qits-2227, same sweep): no open connection for that long — counted from its last connection's
  close, or from this process's start for a target it has not seen since — and every RUNNING CI or
  RELEASE (qits-3371) lease and every GRANTED lease with a work key (qits-3565) on it is FAILED and
  every ENDING lease of any type ENDED, `ended_at` the sweep's
  instant, `detail = "target <name> offline since <instant>"`, announced, and audited as
  `LEASE_ABANDONED` by `qits-system`. The deadline is long because the runner's socket crosses the
  network between node and platform, which an outage can cut while the node runs on (2026-11-12: 85 minutes). RUNNING WORKSPACE,
  DESK and AGENT leases are left alone: their agent sessions survive an outage of any length today, and a
  FAILED lease's container is removed by the runner that comes back. A GRANTED lease without a work
  key never gets this far — the requeue above takes it after the reconnect grace.
- **A GRANTED lease its runner does not start has a deadline too** (qits-3565, same sweep), on a
  connected target as well: one whose runner has sent no STARTING detail since the grant, past
  `granted_at + qits.system.leases.granted-deadline` (PT30M; healthy RELEASE starts were seen silent
  for 20 minutes), has its target's estate sent once more and a health check asked for. Still
  GRANTED and silent `granted-grace` (PT5M) after that nudge — or at the deadline, when no connection
  serves the target — it is settled: without a work key QUEUED again with `avoid_target_id` set to
  that target (`detail = "target <name> did not start the lease (granted <grantedAt>); queued
  again"`, `LEASE_REQUEUED`), with one FAILED (`detail = "target <name> did not start the lease
  within <granted-deadline> (granted <grantedAt>)"`, `LEASE_GRANTED_DEADLINE`), since its work volume
  would pin it straight back. When the nudge went to the connection still serving, the runner
  ignored it: the target is quarantined first (`its runner did not start lease <id> within
  <granted-deadline> of its grant`) and the lease recorded on its row (`unstartedLease` in the
  target view), where the gating `starts` health check holds the quarantine for
  `qits.system.targets.healthcheck.starts.cooloff` (PT30M). A target that redialled since the nudge
  is nudged again instead. A lease that reports STARTING with a detail (`pulling …`) is left alone.
- **An ENDED lease is collected after `qits.system.leases.ended-retention` (PT24H)** (qits-3035,
  `control/LeaseRetention`, every `gc-interval`, PT1H): every owner's ENDED leases that ended
  (else were asked for) before then are deleted, `gc-batch` (1000) per transaction. The newest
  granted lease of each target and slot type is kept, since placement prices that type at its
  charge. `GET /system/api/leases` lists no ENDED lease unless `state=ENDED` is asked for.
- **An ended command is collected after `qits.system.leases.exec-retention` (PT24H)** (qits-3545,
  `control/LeaseExecRetention`, on the lease schedule): every RELEASE lease's commands that are not
  RUNNING and ended (else were asked for) before then are deleted, `gc-batch` per transaction. The
  newest `exec-keep` (100) of each lease stay. A standing preparer is never ENDED, so its commands
  went nowhere before: 1,742 on 2026-12-10.
- **`target_audit`**: who did what to a target or lease beyond its owner's doors (`TargetAuditLog`,
  its own transaction per row): actor, `qits:*` roles, target, lease, operation, outcome, detail.
- **Docker on a target, over the runner socket** (epic qits-1621, `api/TargetDockerController`,
  `api/LeaseLogsController`): `qits:admin`, `qits:admin-agent` and `qits:desk-admin` only; `{id}` is
  the target's UUID or its name. Each call sends one `docker` frame (`runner/TargetDocker`) and
  waits for its `docker-result` — `qits.system.targets.docker.timeout` (PT30S), an exec its own
  `timeoutSeconds` (default 30, at most 120) plus `docker.exec-grace` (PT10S), a disk usage or volume sizes
  `docker.disk-usage-timeout` (PT135S: the runner's own 120 s for `docker system df`, qits-3677) — on the REST worker
  thread, never the socket's. The runner answers only for its own resources (name prefix and owner
  label). OK 200; NOT_FOUND 404; REFUSED 403 `DOCKER_REFUSED` (the runner's own container, a bad
  argument); FAILED 502 `DOCKER_FAILED` with docker's words; no answer 504 `DOCKER_TIMEOUT`; no live
  socket 409 `TARGET_UNAVAILABLE` "target <name> is not connected". A log is `text/plain` with
  `X-Qits-Truncated: true|false` (the runner caps at 1 MiB); an exec answers `{exitCode, stdout,
  stderr, truncated}`. An inspect's `Config.Env` `KEY=VALUE` and `Config.Labels`/`Labels` values, and
  a listing row's `Labels`, are `***` where the key matches
  `(?i)(TOKEN|SECRET|PASSWORD|PASSWD|CREDENTIAL|API_?KEY|PRIVATE_KEY|AUTH)` (`control/DockerRedaction`);
  a log and an exec's output are redacted by the runner. `GET /leases/{id}/logs` finds the lease's
  target, lists its containers and takes the one labelled `qits.system.runner.lease=<id>`.
  `GET .../docker/disk-usage` (qits-3677) is the runner's `DISK_USAGE`, `docker system df`: it
  answers `{types: [{Type, TotalCount, Active, Size, Reclaimable}]}` as docker printed it (sizes in
  docker's own human units; nothing in it names a secret), and an answer that is not such an object
  is a 502 `DOCKER_FAILED`. `GET .../docker/volume-sizes` (qits-3677) is the runner's `VOLUME_SIZES`
  for its own volumes only: `{volumes: [{name, ownedBy, sizeBytes, links}], truncated?}`, with
  `sizeBytes`/`links` null where docker did not measure (never 0). It waits the same PT135S, since
  docker walks the volumes for up to 120 s — the reason it is its own door and not a flag on the fast
  `GET .../volumes` listing. Another shape is a 502 `DOCKER_FAILED`; a runner older than
  2026.1211.111608 drops the unknown op, so it answers 504 `DOCKER_TIMEOUT`.
  `GET /leases/{id}/log-page?cursor=` (qits-3408, qits-3497) finds the container the same way and
  asks the runner's `LOG_PAGE` (`docker logs --timestamps --since <instant>`); it answers `{leaseId,
  text, truncated, next, cursor}`. `cursor` is the position after the page, an opaque token
  (`<instant>~<n>`: the last line's instant and how many lines at it the log holds up to there);
  passed back, the runner is asked from that instant and exactly those `n` lines are dropped, so
  every line comes once even when many share a timestamp. Only more than a page (1 MiB) of lines
  at one nanosecond is moved past, with a warning logged. `after=` (an instant: the lines after it)
  and `next` (the last line's timestamp) keep their qits-3408 meaning for the readers built on them,
  and lose the lines that share a page's last instant; an `after` page answers a `cursor` too, and
  both together are a 400. The owner of a RELEASE lease reads it and an operator any; a lease of
  another type is 409 `NOT_A_RELEASE_LEASE`. No page is a 404 with a code: `NO_SUCH_LEASE` (none,
  or another application's, as `GET /leases/{id}` answers it), `STEP_NOT_STARTED` (QUEUED, on no
  target, or GRANTED with no container yet: ask again), `STEP_LOG_GONE` (past running and its
  container is not there).
  **Every call is one `target_audit` row written before the answer** — `DOCKER_<OP>`, the container
  or volume, `args {tail, since, argv, timeoutSeconds}`, outcome `OK | NOT_FOUND | REFUSED | FAILED |
  TIMEOUT | NOT_CONNECTED | BAD_REQUEST` (an unknown target is NOT_FOUND with no target id); reading
  the audit is not itself audited.
- **OOM kills** (qits-1818): an `inventory` carries the node's memory (`nodeOomKills`,
  `kernelOomKills`, `memoryMaxBytes`, `memoryTotalBytes` since qits-2362, `builderMemoryBytes` since
  qits-2503, `memoryAvailableBytes`, `swapTotalBytes`, `swapFreeBytes` and
  `memoryPressureFullAvg300` since qits-2844) and each lease's (`oomKills`, `oomEvents`, `memoryPeakBytes`,
  `oomKilled`), all nullable. A target shows them as `memory {nodeOomKills, kernelOomKills,
  memoryMaxBytes, memoryTotalBytes, builderMemoryBytes, builderConcurrentBuilds,
  memoryAvailableBytes, swapTotalBytes, swapFreeBytes, memoryPressureFullAvg300,
  nodeMemoryReserveBytes, reportedAt}` (`nodeMemoryReserveBytes` is this service's figure, the reserve
  in effect — qits-2844). The qits-2844 four are the host's: the runner's container reads the
  host's `/proc/meminfo` (MemAvailable, SwapTotal, SwapFree) and `/proc/pressure/memory` (`full
  avg300`, 0–100), so a swapping host shows here; they are displayed only, placement never reads
  them, and a report without them (an older runner) stores null like every other node fact. A
  lease as `oomKills`, `oomScope` (`LEASE` when it hit its own limit,
  `NODE` otherwise, null without a kill — `Lease.oomScope`), `memoryPeakBytes`, `oomKilled`. A
  lease's counters and peak never move down and a missing value keeps the stored one, so an EXITED
  lease keeps its last sample; an old-shaped inventory changes none of them.
- **Events**: `TargetLeaseChanged` on every state change, and when a lease's `oomKills` rose (with
  `oomKills`, `oomScope`, and docker's `oomKilled` once reported, qits-3408; a sample without a kill
  publishes nothing); `TargetOomKilled` when a
  target's node counter (`nodeOomKills`, else `kernelOomKills`) rose — `delta`, and the `projectIds`
  of the leases occupying it then, each the project's slug (qits-2956; its id when the slug cannot be
  had), and the `leaseIds` the same inventory credited with a kill (qits-3739; empty when none was —
  the node's own processes, or a lease whose exit lands later; absent from an older payload, read as
  empty); a first value is the baseline and a drop (a reboot) the new one;
  `TargetLoginChanged` on every sign-in change, `TargetConnectionChanged` when whether a target's
  runner serves it flips (a handover publishes nothing); `TargetDeleted` (qits-2022) once `DELETE
  /targets/{id}` decommissions a target — never for a 404 delete. Owners also reconcile from `GET
  /leases`.
- **Registration check** (qits-2022): `POST /targets/{id}/registration-check` `{subject}`,
  `qits:system` only — 200 `{targetId, targetName}` when `subject` is the target's live
  registration token's subject, 403 otherwise (the subject differs, or none is live), 404 unknown
  target. The same comparison `register` makes, for a service with its own idp client (eg.
  qits-network-access) to ask without attempting a registration itself; it never answers what the
  stored subject is.
- **Store**: postgres (`resources: postgresql:db, postgresql:eventstream:…` in deployments.yml),
  flyway `db/system/migration`, named persistence unit `system`.

### Installing a target without a tunnel

This service is private (qits-2742): it serves `system.qits.<domain>` itself, and public
DNS answers that name with the service's address on qits-private (`10.231.0.0/20`), which only the
tunnel routes. A new machine has no tunnel yet, so `install.sh`, the network join and the
registration cannot reach the platform. Until onboarding (qits-2749) exists, the machine joins by
hand over SSH to the platform server. It needs two services before its tunnel is up: this one
(`install.sh`) and qits-network-access (the `qits-node-tunnel` download and the join). Each serves
its own name on 443 with the real certificate, so forward each one, and TLS stays valid:

1. On the platform server, forward both services to the server's loopback (`<env>` is `dev` on
   this estate):

       docker run --rm -d --name target-join-system --network qits-private \
         -p 127.0.0.1:18443:443 alpine/socat TCP-LISTEN:443,fork,reuseaddr TCP:<env>-qits-system:443
       docker run --rm -d --name target-join-na --network qits-private \
         -p 127.0.0.1:18444:443 alpine/socat TCP-LISTEN:443,fork,reuseaddr TCP:<env>-qits-network-access:443

2. On the joining machine, forward both ports to two loopback addresses, and point each name at
   its own address for the time of the install:

       sudo ssh -N -L 127.0.0.2:443:127.0.0.1:18443 -L 127.0.0.3:443:127.0.0.1:18444 <server>
       # /etc/hosts, temporary:
       127.0.0.2 system.qits.<domain>
       127.0.0.3 network-access.qits.<domain>

3. Run the install line from the Targets page with `sudo`, as usual. `join_network` now succeeds,
   and the tunnel comes up. The registry login and pull come after the join, so they already go
   through the tunnel. The runner container does not read the host's `/etc/hosts`: it registers
   and opens its socket through the tunnel, where public DNS answers each service's address.

4. Remove the `/etc/hosts` lines and close the SSH session, then
   `docker rm -f target-join-system target-join-na` on the server. From then on every call goes
   through the tunnel.

A device or a workstation joins another way: see qits-network-access-service's README "Joining by
hand".

## Config

All under `qits.system.*`, defaulted in the domain jar at ordinal 100 and overridable per
deployment as `QITS_SYSTEM_*`. The defaults and the reasoning are in
`system/src/main/resources/META-INF/microprofile-config.properties`; the short list:

    docker.binary=docker                  docker.call-timeout=PT20S
    docker.max-output-chars=2000000       docker.config-dir=/tmp/qits-docker
    logs.max-tail=5000                    logs.max-chars=262144
    glances.image-repo=mirror.dev.localhost:8080/hub/nicolargo/glances
    glances.image-version=4.5.6-full      glances.args=      glances.pull-at-startup=true
    terminals.linger=PT60S                terminals.glances-linger=PT3S
    terminals.max-sessions=8
    terminals.scrollback-bytes=262144     terminals.write-timeout=PT5S
    terminals.owner=${quarkus.application.name}

One more is the service's own, in `service/src/main/resources/application.properties`:
`terminals.origin-domain=qits.${QITS_DOMAIN}` (qits-2356), the anchor the terminal socket's origin
check admits besides the request's own host — `https` on the default port, that name or any name
under it — so the landing app's apex can dial the socket while a foreign page still gets a 403.

The targets module's keys are `qits.system.targets.*`, defaulted in
`targets/src/main/resources/META-INF/microprofile-config.properties`: `tenants.<app>`,
`slot-images.{ci,workspace,desk,agent,release}` (release: any `qits/build-images` repository),
`release.idle-memory=128m` (qits-3950: the limit of a 0 MB RELEASE lease),
`release.checkout-memory=1g` (an IMAGE_BUILD lease's client container),
`release.image-build-memory=4000` (qits-3886: the MB of an IMAGE_BUILD lease that names none), `probe-image` (optional: the probe runs the newest WORKSPACE,
else DESK, else AGENT, lease's image first), `node-mirror-image` (optional, qits-3003: an override of
the node mirror's full image; unset is the pinned `MirrorNodeImage.VERSION`, qits-3010), `registry-mirrors.{registry-hosts,mirror-hosts,
upstreams}`, `runner-version-override`, `reconnect-grace=PT2M`, `offline-grace=PT3M` and
`offline-check-interval=30s` (qits-3962), `silence-limit=PT1M` and
`silence-check-interval=15s` (qits-2944: a runner connection silent that long is dropped),
`commission-reconcile-interval=1h`,
`public-url` (wss base), `estate-interval=PT1M`, `node-memory-reserve=2g` (qits-2362: a target's lease capacity is min(memoryMaxBytes, memoryTotalBytes) less this, kept for the node's own processes; a target's own `nodeMemoryReserve` replaces it for that target, qits-2844; the shared buildkitd is charged separately, at its reported builderMemoryBytes, on a target that takes CI — qits-2503), `healthcheck.schedule`, `healthcheck.timeout=PT5M`,
`dialback.threshold=3` and `dialback.cooloff=PT30M` (qits-1809: that many RUNNING CI leases in a row
ended `never-dialled-back` — or CI leases that ran and EXITED before that end, qits-2382 — quarantine
the target, and the gating `dialback` check holds it for the
cool-off; a GRANTED CI lease its runner reports FAILED, one it could not start at all, counts in the
same streak, qits-525, so a target that cannot start CI leases is quarantined with a `start:` reason
instead of being granted run after run to fail),
`idp.{url,client-id,client-secret}`, `docker.timeout=PT30S`, `docker.exec-grace=PT10S`, `docker.disk-usage-timeout=PT135S`. Beside them, `qits.system.leases.ending-deadline=PT10M`, `absent-deadline=PT30M`,
`ending-grace=PT2M` and `ending-check-interval=60s` (the ENDING deadline), `granted-deadline=PT30M`
and `granted-grace=PT5M` (the GRANTED deadline, qits-3565), and
`qits.system.targets.healthcheck.starts.cooloff=PT30M` (the gating `starts` check).

## Direct ingress (qits-3260)

`system.qits.<domain>` was served by the private edge until qits-3261. With `qits-ingress-core` the
service takes its callers itself: `tls: wildcard` and `ingress: direct` are both set. How the two
switches behave:

| `deployments.yml` | What happens |
| --- | --- |
| no `tls` key | Plain HTTP on 8080, no gate. It worked only behind an edge. With the edges retired, it is no longer an option. |
| `tls: wildcard` alone | The deployer hands over the platform certificate. At run time the library turns on TLS on 443 (`certificate_reload: restart`), the gate on 8080 and 443, CORS, 421 for a TLS request to another name, and a 5 s shutdown delay. This was the step while an edge still owned the name; now `ingress: direct` is the only mode. |
| `tls: wildcard` and `ingress: direct` (now) | The cutover: qits-dns points the name at the service. Nothing changes inside it. |

**The gate** accepts a `qits-platform` JWT, a `qits_tok_` (as a bearer or a Basic password,
introspected at idp with this service's own idp client), `Basic oauth2:<JWT>` and a Basic client id
and secret. The routes always see `Authorization: Bearer <JWT>`, so `@RolesAllowed` judges as
before. Without a credential only `/system/q/health/*` answers, and the paths below; anything else is
401. If idp cannot be reached, the answer is 503. Inbound `X-Qits-*` headers are dropped unless the
caller holds a `qits:system` JWT.

**No anonymous path; session paths for swagger-ui.** `/system/q/swagger-ui` and `/system/q/openapi` open
with the `qits-session` cookie alone, as the retired edge let them.

**The terminal's WebSocket bearer.** A browser offers its bearer as the subprotocols `qits.bearer,
<JWT>`. The gate moves it into `Authorization` and leaves `qits.bearer` for the endpoint to select,
so `quarkus.websockets-next.server.supported-subprotocols=qits.bearer` is set. (The retired edge did
the move itself and answered the marker.)

**What the native image resolves.** A native image reads `application.properties` (and
`META-INF/microprofile-config.properties`) at ordinal 0; the JVM build at 250. A line there for one
of the library's keys could hold in every test and not ship. `NativeConfigResolutionTest` resolves
the configuration the way the native image does and fails on such a line.

**Every caller, proven on 8080 and 443** (`ingress/IngressCallersTest`), in the credential form its
code sends:

| Caller | Credential | What the test does |
| --- | --- | --- |
| Every execution target's runner (`/system/targets/socket`) | a WebSocket with its target-runner JWT in `Authorization` | the handshake passes (101); without a credential it is 401 |
| The landing page's terminal (`/system/api/terminals/{id}`) | `Authorization`, as the retired edge sent it; the subprotocols `qits.bearer, <JWT>`, as a browser sends it | both handshakes pass, the subprotocol one selects `qits.bearer`; a `qits:system` JWT still gets the role check's 403 |
| qits-ci, qits-projects, qits-workspaces, qits-bootstrap (wire alias) | their client-credentials JWT (`qits:system`) | targets and leases reach their routes |
| A node's install line (`GET /targets/install.sh`) | the target's registration `qits_tok_` | 200 |
| The landing app | a person's JWT, from the landing origin | CORS preflight and the target list |
| The `qits` CLI and its MCP service | a person's JWT; a `qits_tok_` | the target list |
| A signed-in browser (`api-docs`) | `qits-session` cookie | swagger-ui and the API document; the API stays refused |
| The deployer's probe | none | `/system/q/health/ready`; everything else is 401 |

The gate's idp calls are in the idp pact, made by the library's own `IdpCalls` in
`IngressIdpPactTest`.

**Revert:** delete `tls: wildcard`, or set `QITS_INGRESS_TLS_ENABLED=false` with `qits deployments
settings set` and deploy again.

## Building

    ./mvnw clean verify -Dquarkus.http.test-port=0

Needs no node and no submodule. Port 0 is not optional on the deployment host: 8081 there is the
platform's own npm registry. Always `clean` — incremental compilation leaves stale generated classes behind.

Add `-DskipITs=false` to run `PackagedSurfaceIT` against the fast-jar, and `-Dnative` to build the
binary and run the same IT against it. The native build is the only thing that proves the FFM
metadata and `setsid` survived into the image.

No docker is needed for any of it: the suite points `qits.system.docker.binary` at a shell script
that answers like docker and turns `exec -it` into a real echo loop on a real pseudo-terminal.
