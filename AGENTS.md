# qits-platform-system — working notes

Read `README.md` first: it defines what this service reads, the two docker output shapes, the
terminal lifecycle and the config keys. This file is the working conventions on top of it.

## The rules that shape everything

**This service READS; it does not act** — with ONE recorded exception, the `targets` module. No
scale, no restart, no rm of anything it did not itself create, no config or secret write. The
vocabulary is reads plus `run`/`exec` of a terminal and `rm -f` of this service's own labelled
containers. Adding a write is a decision about what this console IS, and it belongs in
`qits-system-plan.md` before it belongs in a commit here.

**The exception is `targets/` (qits-1481), and it is confined there.** `qits-system-plan.md`
("Execution targets (qits-1481)") amends the rule above for that module only: it writes `target`,
`lease` and `work_volume` rows in this service's own postgres, and sends runner control over its own
socket to a qits-system-runner. It never calls `DockerCli` — the docker on a target is the runner's,
not this service's — and nothing in `system/` writes because of it. A write anywhere else is still
the decision the paragraph above describes.

**The contract is pinned by `qits-system-plan.md` in the qits-qits wrapper.** The route shapes, the
wire names, the config keys and the terminal protocol are written down there and two repositories
build against them. Changing one of those shapes is a plan edit and a conversation.

**A clone of this repo alone builds and tests green** — no monorepo, no docker, no prior
`mvn install` elsewhere, no credentials. That is why the poms duplicate versions instead of
inheriting them, and why the suite forks a shell script instead of a daemon.

**The one thing it needs besides Maven Central** is the platform's own Maven repository, for
`qits-auth-core`, `qits-arch-rules` and `qits-containers-driver`. `<repositories>` in the root pom points at
`${qits.maven.repository.url}` (`https://registry.qits.wohlben.eu/artifacts/maven/maven` by
default), which answers 401 without the commissioned client; the image build supplies it through
`.qits-maven-settings.xml`, which mirrors the exact repository id `qits-maven` — an exact id match
is what gets past Maven's `external:http:*` blocker.

**The gate is `./mvnw clean verify -Dquarkus.http.test-port=0`**. It needs no node and no
submodule. Always `clean`. Port 0 is not optional on the deployment host.

## The targets module (qits-1481)

`targets/` is a library jar, package `eu.wohlben.qits.system.targets`, with its doors, its socket and
its schedules in it; `service/` discovers them through the jar's jandex index. The dossier pages
"Targets in qits-system: data, doors, allocation", "The runner: qits-system-runner-daemon" and
"Leases and tokens per slot type" (epic qits-1481) are the spec; `qits-system-plan.md` pins the wire.

    entity/    Target, Lease, WorkVolume, TargetAudit, WarmImage — named persistence unit `system`,
               flyway db/system/migration

New ids are UUIDv7: mint them with `eu.wohlben.qits.id.Ids.newId()`; a SQL backfill that mints ids
uses `uuidv7()`. `UUID.randomUUID()` only for secrets, nonces or kept prefixes, under
`@RandomUuid` (qits-2910).
    control/   SlotAllocator (pure), TargetAllocation (runs it, writes grants, builds estates),
               Targets, Leases, WorkVolumes, OwnerIdentity, LeaseSpecs, TargetEvents, TargetsConfig,
               LeaseEndingDeadline, TargetAuditLog, DockerRedaction (pure), WarmImages,
               DockerSizes (pure)
    api/       TargetController (/targets), LeaseController (/leases), WorkVolumeController,
               TargetDockerController (/targets/{id}/docker), LeaseLogsController
               (/leases/{id}/logs), LeaseLogPageController (/leases/{id}/log-page),
               LeaseExecController (/leases/{id}/execs), ReleasePreparerController
               (/release-preparer),
               DockerDoor (their audit and status mapping)
    runner/    TargetRunnerSocket, TargetRegistry, TargetHealth, TargetDocker, TargetFrames, TargetPins,
               TargetAddresses, TargetLoginCommand, TargetInstallScript, TargetCommissionReconcile,
               SocketBearerLifetime, TargetSignIns
    idp/       TargetRunnerCommissioner (kinds target-runner, target-runner-registration,
               node-mirror)
    projects/  ProjectSlugs, ProjectListing, HttpProjectListing (qits-2907): the slug of the
               project a lease belongs to, which TargetLeaseChanged names as `projectId` — the
               lease's own project_id, else a qits-projects DESK lease's ownerRef; the slug read
               from qits-projects' GET /projects with the `qits` client bearer, kept, off the
               caller's thread, null when it cannot be had. Pact: ProjectsConsumerPactTest
    events/    TargetLeaseChanged, TargetLoginChanged, TargetConnectionChanged, TargetOomKilled
               (qits-eventstream),
               SoftwareReleaseListener (durable, consumes qits-ci's SoftwareRelease)
    issues/    LoginIssues, LoginIssueDesk, HttpLoginIssueDesk, EgressClaudeLogin,
               HttpEgressClaudeLogin, JsonDoor (qits-2904): the sign-in issues, below

**The allocation rule is pure, and only `SlotAllocator` spells it.** `n_total < T and n_total + 1 +
Σ_{u≠t} max(0, r[u] − n[u]) ≤ T and (m[t] unset or n[t] < m[t])`, reservations ignored when `Σ r >
T` (the maximum `m` never is), one queue `priority desc,
requested_at asc`, pins considered on their target only, the most free slots then the name (an
unpinned lease's `avoid_target_id` among the other targets first, qits-2382), nothing
for a quarantined or disconnected target, and the sign-in gate for WORKSPACE, DESK and AGENT. A
reservation holds slots for one type; it is not a limit, so a type may use more while shared
slots are free. A maximum (qits-1813) is the limit, per type and optional: null is no ceiling, and
the patch door keeps it at or above its type's reservation. Memory is one more conjunct (qits-2362):
`C unknown or M + Σ_{u≠t} max(0, r[u] − n[u]) × c[u] + [takes CI] × B + c ≤ C`, where `C` is the smaller of the target's
`memory_max_bytes` (root `memory.max`) and `memory_total_bytes` (`/proc/meminfo` MemTotal) less
the target's reserve — its own `node_memory_reserve_bytes` when an operator set one (qits-2844, the
patch door's `nodeMemoryReserve`; null clears it), else `qits.system.targets.node-memory-reserve` (2g;
a null figure is skipped, both null is no memory check — localhost and the workstation, whose root
`memory.max` is `max`, are sized by MemTotal). The per-target reserve exists because localhost is the
platform host: the platform's swarm services run there uncapped beside its leases, which the global
reserve does not cover, so 16 − 2 = 14 GiB granted a 4g desk and a 4g agent and the host swapped
(`NodeMemoryReserveTest`). `TargetAllocation.capacityOf` is the one sizing, for placement and the
patch door's memory check alike — the host facts a runner reports beside MemTotal
(`memory_available_bytes`, `swap_total_bytes`, `swap_free_bytes`, `memory_pressure_full_avg300`,
qits-2844, V15: the host's `/proc/meminfo` and `/proc/pressure/memory` `full avg300`) are stored and
shown in the target's `memory` only, and never enter it; `M` the `spec.limits.memory` charges (`DockerSizes`) of its GRANTED, RUNNING and ENDING
leases, `c[u]` the charge of the newest lease of type `u` granted there (0 if none), `c` the
candidate's (0 without a limit; `memorySwap` is never charged), and the reserved term dropped when the
reservations are ignored as slots (`Σ r > T`). Reservations the memory cannot meet are honoured in
priority order, CI first (qits-2515), never dropped whole: the term is `Σ_{u≠t} max(0, h[u] − n[u]) ×
c[u]` with `A = C − [takes CI] × B` and, for `u` in CI, WORKSPACE, DESK, AGENT, `h[u] = min(r[u], ⌊A /
c[u]⌋)` (`r[u]` when `c[u] = 0`), `A −= h[u] × c[u]` (`SlotAllocator.honouredReservations`); when they
fit, `h = r`. `B` is the shared buildkitd's
memory cap (qits-2503, `builder_memory_bytes`; null from an older runner is 0), less the release
memory the target offers (qits-3957, `TargetAllocation.builderChargeOf`): the ack names that release
memory as `builderMemory` and the runner runs its builder under all of it, so it is one budget held
back once; a target that offers none keeps the runner's `BUILDER_CONCURRENT_BUILDS × 8 GiB`. Image builds run in the builder's cgroup, outside a CI lease's own limit,
so it is charged once on a target that takes CI — `r[CI] > 0`, `n[CI] > 0`, or a CI candidate
(`SlotAllocator.takesCi`, the same test `TargetHealth` counts `buildkit` by) — and never on a
workspace-, desk- or agent-only target. It comes off `A` before any reservation is honoured: fixed overhead,
not a reservation. The node reserve is the node's own processes, not the builder.
A CI lease with `builds` (qits-2568, qits-ci's `build: true`) also needs `W unknown or b < W + 1`:
`W` the runner's `builder_concurrent_builds` (the build gate's width), `b` the target's occupying
leases with `builds` (`SlotAllocator.Builder`, `TargetAllocation.buildingInTransaction`). Checked
after slots and before memory; a lease without `builds` is never held by it.
`TargetAllocation` reads those from the rows; `SlotAllocator.Memory.capacity` takes
the min of every known figure (`memory_max_bytes`, `memory_total_bytes`). At 6g a lease and an 8 GiB
builder, ws-proof (16 GiB − 2 GiB = 14 GiB, ci 2 and workspace 1 reserved: 18 GiB) honours ci 1 and
workspace 0 (`A = 14 − 8 = 6`), so it always keeps one 6g CI lease (0 + 8 + 6 = 14) and takes no
workspace (0 + 6 + 8 + 6 = 20 > 14), whichever is queued first; at 32 GiB it honours ci 2 and workspace
1, and a workspace fits while `M + 12 + 8 + 6 ≤ 32`. The workstation (29.2 GiB) runs three
concurrent 6g leases, not four, once it takes CI. Change it in
`TargetAllocatorTest` first: the dossier's worked example is the first table there.

**RELEASE is a pool of MB, not slots** (qits-3371). `SlotAllocator.ReleasePool`: a target offers
`P` MB (`max_release_memory`). Every RELEASE and IMAGE_BUILD lease holds `h = max(u, ⌈limit⌉)` MB of
it (`ReleasePool.hold`, `TargetAllocation.poolHoldOf`, qits-3950): `u` its MB, `limit` the memory
its container runs under (the estate's per-lease `memory`, else `spec.limits.memory`). The pool is
the ONE budget for all release work on a target (qits-3950): a request container or a preparer at 0
MB runs under `release.idle-memory` (128m) and holds 128; its owner grows it for each command and
gives it back after, so the pool holds what runs, never what waits. There is no standing preparer
budget. Its leases hold `U`, and a lease fits when `P > 0 and U + h ≤ P`, whatever their number;
one with `h > P` never fits there and says so. Each pool is served oldest first: a lease or growth
bound to a target that waits for pool memory holds back what it waits for from every ask behind it
in that pass (`ReleasePool.reserved`, `open()`), so a small ask never passes a big one there and a
big one never starves; an ask that never fits holds nothing back. Release leases are asked against the pool only and charged to nothing else:
`P × 1 MB` comes off `C` in `TargetAllocation.capacityOf`, like the reserve, and
`committedInTransaction` leaves out every lease of a release type. RELEASE is left out of `n_total`,
the slot rule, the reservations and `slotsByMemory`; `fits` never grants it. Placement takes the
least loaded target with room: the largest share of its pool open once held, waited-for and bound
MB are off (`morePoolFree`), so a burst spreads over every release target by its budget
(`aBurstOfTwentyRequestsSpreadsOverEveryReleaseTargetByItsBudget`). A target holds only as many provisioned
requests (volumes a live lease mounts, or held under `release.provision-grace`, 10m, ago and never
mounted; never purged ones) as it runs at once (qits-3958, `SlotAllocator.takesAnotherRequest`): while
its CPUs are not all busy and its requests fit its release memory, each at its volume's
`peakReleaseMemory`, one with no step run yet (and the new one) at the request estimate
(`requestEstimate`, qits-4016): the `release.estimate-percentile` (75) of the peaks of the newest
`release.estimate-requests` (20) release requests that ended, fleet-wide. A request's peak is kept in
`release_request_peak` when its volume's purge is asked for (`WorkVolumes.keepPeak`), as the volume row
goes; while fewer than 20 have ended, each missing one counts at `release.image-build-memory`. Live
volumes are not in it, so one heavy request that runs moves nothing. And never more requests than it
builds at once (qits-3977, owner ruling: "if it can only run one build, it should only prep one
build"; qits-4005, `SlotAllocator.buildsAtOnce`): its release memory over that estimate, at most its
cores over `release.cores-per-build` (4), at least 1. Not the shared builder's width
(`builder_concurrent_builds`): since qits-3959 each request builds its images in its own container,
so the builder bounds only the CI and IMAGE_BUILD builds that go through it. The target view's
`releaseMemory.requestsAtOnce` shows the figure. When
every target is full, `PUT /work-volumes/{key}` answers 409 `RELEASE_TARGETS_BUSY` and the caller
asks again later. A hold may name the target (`?targetId=`, qits-3964), so qits-release can move a
request that waits on a full node: the new volume goes there only while the target takes one more
request, the same check a new request is placed by (qits-4022,
`TargetAllocation.takesAnotherRequestInTransaction`), and with `&force=true` (a person's move by name)
whatever its load; a target not available, offering no release memory or, without force, at its bound
answers 409 `RELEASE_TARGET_UNAVAILABLE`. A request whose container ended at a gate counts on no
target; when it resumes, its first RELEASE lease is refused with the same 409 while the target of its
volume is at its bound (qits-4037, `TargetAllocation.takesItsRequestInTransaction`), so qits-release
moves it or purges the volume and holds it again to wait in the queue. Release runs go in order (qits-3950): a run is
one release request, the work of a `rel-` work key with a volume, and its order key is its priority
(the highest of its live leases', the request's priority as qits-release sends it), then when its
volume was held, then ask time. Every release-type ask of a run (its leases, growths and image
builds, on its target and, unpinned, across targets) goes by that key, so a run of a higher priority
goes first, and of the same priority the one that started first, whenever it asks. `PUT
/leases/{id}/priority` (owner only) moves every live lease of that lease's run to the priority
given: the owner re-ranks a request's work as its priority changes. It never makes a lease, and a
lease past running answers 404. A run that proceeds (qits-3977: a command
runs in one of its leases or ended there under `release.keep-grace`, 60s, ago, an image build of it is
placed, or a lease of it asks to grow) keeps on its volume's target its peak less what it holds there, with no fixed floor (qits-3958;
`WorkVolume.peakReleaseMemory`, `TargetAllocation.Runs`): no run after it in that order may take
that, so it keeps its turn between its steps. A run that idles at a gate, for an approval or after a rejection keeps nothing,
and what runs keep on a target is never more than it offers: 2026-12-16 five idle runs kept 22792 MB of
qits-laptop's 13000 and a step waited with 11488 MB free. The capacity read (`GET
/targets/capacity`) places growths and keeps as a pass does, so a target whose steps wait reads no
room and qits-release's relocation (qits-3964) moves them. A run of a higher priority does not see what a lower
one keeps; it takes what that one frees, and never stops a step that runs. A waiting unpinned ask holds back what it waits for on
the target with the most open. The preparer's growths take the oldest run's key there and see no
keeps: every run's checkout runs in it. Before qits-3950 a 0 MB lease took nothing from the pool and was
charged in `M`: the pool read 0 used, every placement went to the biggest offer, and 22 containers
starved the workstation's preparer for 5 hours (2026-12-15). `releaseUsedInTransaction` is the one
figure placement, the target view's `releaseMemory` and the capacity read show.
`Leases.releaseLimit` writes the container limit (`<u>m`, or the checkout limit) over the owner's.
A volume is held with no lease by `WorkVolumes.commission` (`PUT /work-volumes/{workKey}`, RELEASE
tenants only), on `SlotAllocator.volumeTarget`, which ranks by pool free less what is bound there
and not held yet (`TargetAllocation.pendingReleaseInTransaction`: QUEUED release leases pinned
there, waiting growths, and the checkout limit for each release volume no live lease mounts), so a
burst of requests spreads; the estate's `workVolumes` names every volume a target holds so the
runner makes it. The capacity read answers MB for RELEASE.
**The CPUs hold release work back, nothing else does** (qits-3958). The runner reports
`node.cpuCount` and `node.cpuLoad1` (1-minute load); `TargetFrames.cpuOf` reads them from the frame
itself, so a protocol jar older than the runner still sees them, and `Targets.recordCpu` writes
`target.cpu_count`/`cpu_load` (V30) and asks for a pass when busy flips. A target is busy when its
load is at least its cores (`SlotAllocator.Cpu`): then no release ask that adds pool memory is placed
there (`releaseRefusal`, `chooseRelease`; an idle container still is), and it takes no new request.
Placement takes the target with the largest idle share of its cores first (by tenths), then the pool
share. Unknown CPUs (an older runner) never hold anything back. qits-release asks each step at what it
learned it needs (its measured peak plus a margin, capped by its declared memory), so the pool is the
memory really used.
`ReleaseAllocatorTest` is the table; `ReleaseLeasesTest` the APIs and the volume's life.
IMAGE_BUILD takes MB of the same pool and is also held by the target's builder (qits-3886,
`ReleasePool.builderFits`): `G = 0 or G + u ≤ B_MB`, `G` the MB of its occupying IMAGE_BUILD leases
(`TargetAllocation.imageBuildingInTransaction`), `B_MB` `builder_memory_bytes` in MB (null: not
checked). Every image build runs in that one buildkitd's cgroup, so the pool alone granted six 4000 MB
builds into an 8 GiB builder and the kernel killed them. Since qits-3957 `B_MB` is the target's
release memory (the ack's `builderMemory`, which the runner runs its builder under and reports back),
so a 40000 MB workstation runs six 6000 MB builds at once, and `SlotAllocator.releaseConcurrency` is
bounded by `B_MB` in requests too, never by the CI gate's width. A changed release memory re-acks the
runner (`Targets.patch`, `slotsChanged`). A missing or 0 `releaseMemory` on IMAGE_BUILD
is `release.image-build-memory` (4000), never a 400 and never a lease that reserves nothing.

**A RELEASE step is run, read and judged through the runner** (qits-3408). Its work key, on the
lease and on the hold, starts with `rel-` (`Leases.requireReleaseWorkKey`, 400
`NOT_A_RELEASE_WORK_KEY`). The ack's `slotImages.release` is `slot-images.release`. Its owner reads
the step log with `GET /leases/{id}/log-page?cursor=` (`LeaseLogPageController`): the runner's
`LOG_PAGE` from the cursor's instant, the `n` lines at it already read dropped, so lines that share
a timestamp are never lost at a page end (qits-3497, `LeaseLogPageTest`); `after=`/`next` keep
qits-3408's lossy instant meaning for old readers. No page is a 404 coded `NO_SUCH_LEASE` (also
another application's lease), `STEP_NOT_STARTED` or `STEP_LOG_GONE`; a lease of another type 409
`NOT_A_RELEASE_LEASE`, one audit row a page. The EXITED lease, its end and its `TargetLeaseChanged` carry `exitCode` and `oomKilled`.
`ReleaseStepsTest` holds them.

**A release request's steps run as commands in one container** (qits-3601, owner ruling
2026-12-09). `LeaseCommands` (`/leases/{id}/execs`, `LeaseExecController`) starts, reads, cancels
and pages commands through the runner's `exec` frame (`TargetExec`); a `lease_exec` row per command,
its env keys only, never a value. At most 4 run in a lease, `release.preparer-concurrency` in a
preparer, one at a time per work key there. A start may carry the caller's `key` (`start_key`,
unique per lease): a repeat answers the command it made (200), unless that one never reached its
runner. Repository code is trusted: no wall between requests.
`PUT /leases/{id}/memory` (`Leases.resize`) resizes a RELEASE lease in place, a request container
or a preparer alike: a size that holds no more of the pool than the lease holds now applies at once
(`poolHoldAt` ≤ `poolHoldOf`; 50 MB to 0 grows, to the 128m idle limit); a growth larger than the
target's whole pool is refused (409 `RELEASE_MEMORY_NEVER_FITS`: raise the target's release memory),
and one queued before the pool was lowered under it is not queued (its detail says so); any other
waits in `release_memory_requested` for the MB it lacks, queued with the QUEUED RELEASE leases
(`TargetAllocation.growthOf`); the estate's per-lease `memory` carries the limit,
`release.idle-memory` at 0 MB. `ReleasePreparers` keeps one standing preparer lease (role
PREPARER, 0 MB, so the idle limit until its owner grows it) on every target that offers release
memory, from the spec of `/release-preparer`; an abandon never fails it. V28 gave every live
RELEASE lease at 0 MB the MB of the limit it ran under, so the deploy shrank no container under a
running command. `ReleaseExecTest` holds them; `ReleaseAllocatorTest` replays 2026-12-15 (22
requests on 10000 MB) pass by pass.

**A RELEASE lease may name its repository, of its own project only** (qits-3545). `POST /leases`
takes `repository: {projectId, name}`; `Leases.requireRepository` refuses it on any other type
(400), a name the node git mirror cannot hold (400, the runner protocol's `LeaseRepository.SEGMENT`,
no `.git`), and a `projectId` that is not the lease's own, or a lease with no project (403
`REPOSITORY_NOT_IN_PROJECT`). That is the only wall: repository code is trusted. `lease.repository`
(V26) keeps the name; `TargetAllocation.EstateEntry` carries it with the lease's `projectId`, and
`TargetFrames.repository` sends both as the protocol jar's `LeaseEntry.repository` (a runner before
it ignores the field). The runner mounts `<projectId>/<name>.git/objects` of the mirror read-only at
`/qits-node-git/<projectId>/<name>.git/objects` (`QITS_NODE_GIT_OBJECTS`) when the mirror holds it;
the preparer sees the whole mirror at `/qits-node-git` (`QITS_NODE_GIT_MIRROR`). The release
checkout writes that path into its own store's `objects/info/alternates`. `ReleaseLeasesTest`
holds the door.

**A RELEASE request's lease may see its git store read-only, and a command its secrets as files**
(qits-3510). `spec.mountPolicy: GIT_READ_ONLY` is checked by `LeaseSpecs.requireMountPolicy`: a
RELEASE request's own lease only (400 `MOUNT_POLICY_NOT_ALLOWED` on a preparer, which writes the
store, and on any other type; 400 for another value). Absent or null is none and the member is
dropped, so every spec without one keeps its hash; set, it is in the stored spec, the view and the
hash, and `TargetFrames.spec` relays it as the protocol's `LeaseSpec.mountPolicy`. `secretFiles` on
a start (`LeaseCommands.Start`) goes out as `Exec.secretFiles` and is not stored. Neither is ever
sent to a runner without the `releaseIsolation` capability (`ReleaseIsolation.supported`, read off
the target's recorded hello): a door that knows the target refuses 409
`RELEASE_ISOLATION_UNSUPPORTED` (create and spec roll: placed target, else work volume's, else pin;
an exec start: the lease's target), and an allocation pass leaves such a lease QUEUED with a detail
(`TargetAllocation.heldForIsolation`) while its target's runner lacks it — or, unplaced, while any
connected release target's does — since the runner pin brings every runner to a version that
reports it. `ReleaseIsolationTest` holds them.

**What the targets could still grant is the same rule, asked, not a second copy** (qits-2573).
`GET /system/api/targets/capacity?slotType=<type>` (the read roles of `GET /targets` and `qits:desk`) answers
`{slotType, held, queued, grantable, targets[{id, name, held, grantable, detail}]}`:
`TargetAllocation.capacity` reads the rows a pass reads (`slotsInTransaction`, the queue as a pass
pins it, a purging volume's lease left out) with no lock and no write, and `SlotAllocator.grantable`
places the real queue first (`allocate`'s own pass), then adds one more lease of the type per target
while `refusal` answers nothing, each charged the type's last charge there, else the estate's newest
charge of the type (`newestChargeInTransaction`), else 0. `detail` is the refusal that stopped the count. qits-projects
reads it for its delivery desk's slots: a desk's capacity is `grantable` WORKSPACE leases, never a
configured number. Change the rule and this follows; `TargetGrantableTest` is its table.

**`slots_total` is the effective total, and only `Targets.recalculateInTransaction` writes it**
(qits-2940). It is the smaller of `slots_setting` (an operator's ceiling: the patch door's `slots`,
or the `slots` a create or a registration-token rotation names, qits-3696, so a target installed
with `slots: 0` is never sized by its memory into slots, or warm images, it was not meant to run)
and `slots_by_memory` (`SlotAllocator.slotsByMemory`: the most leases of one type the capacity holds,
less the builder for CI or once CI is reserved, each type priced by `TargetAllocation.
pricesInTransaction` — its last charge there, else the estate's newest), where either is known,
else `slots_reported`, the hello's `QITS_SYSTEM_RUNNER_SLOTS` (`Target.effectiveSlots`). Every
reader — `SlotAllocator`, the ack, `WarmImages`, `TargetHealth`, the views, the install line — reads
`slots_total` and never the three. A hello writes `slots_reported`; a memory report that moved a
figure, a patch of slots, reservations, maximums or reserve, the boot (`StartupEvent`) and `POST
/targets/{id}/slots/recalculate` recalculate; a moved total goes to `TargetPresence.slotsChanged`
after the commit (a re-ack with the estate, then an allocation pass). A patch judges the total it
results in; a memory report is never refused. `SlotsByMemoryTest` is its table: the workstation 3,
ws-proof 5.

**`login` and `slots` are reported, never a quarantine** (`TargetHealth.REPORT_ONLY`). They fail
the recorded health and its detail; quarantine and reinstatement decide on every other check. A
signed-out target keeps running CI — the allocator's sign-in gate holds only its WORKSPACE, DESK and
AGENT leases — and reservations that do not fit the total are already ignored by the allocator.

**The owner is the bearer, never the body.** `OwnerIdentity` takes the caller's client id (`sub`, or
the forwarded principal) without its `<environment>-` prefix and looks it up in
`qits.system.targets.tenants.*`. A field in a request that names an owner is ignored.

**An operator ends any lease; its owner only its own** (epic qits-1621). `LeaseController.end`
decides by role, and an operator role (`qits:admin`, `qits:admin-agent`, `qits:desk-admin`) wins over
`qits:system`: the operator path (`Leases.endByOperator`) skips the ownership check, ends an ENDING
lease at once with `detail = "ended by <principal>[: <reason>]"`, and writes a `target_audit` row for
every call, refused ones included. `TargetAuditLog` writes each row in its own transaction and never
throws. ENDING has a deadline, `LeaseEndingDeadline` — one nudge (the estate again), then ENDED
after the grace; its `sweep(Instant)` takes the clock, which is how the suite drives it. A nudged
lease ENDED on a still-connected target quarantines that target BEFORE the end (whose pass would grant
the slot back) — only when the nudge went to the connection still serving (qits-2944,
`TargetPresence.servingConnection`): a target that redialled since is nudged again instead, and the same sweep queues again every GRANTED lease without a work key whose target
is not `TargetPresence.present` (qits-1829). Its third pass settles the leases of a target without a
connection for `qits.system.leases.absent-deadline` (PT30M, from `TargetPresence.absentSince`, which
counts from the process's start for a target not seen since): a RUNNING CI or RELEASE lease and a
GRANTED lease with a work key (qits-3565: its work volume pins it there, so it is never queued
again) are FAILED and an ENDING lease of any type ENDED, each a `LEASE_ABANDONED` audit row
(qits-2227). Its fourth pass is the GRANTED deadline (qits-3565), for a connected target too: a
GRANTED lease with no STARTING detail (`Leases.grantedUnreported`) past `granted-deadline` (PT30M;
healthy RELEASE starts were seen silent for 20 minutes) is nudged — its estate again and
`TargetPresence.requestHealthCheck`, the connection remembered in memory — and still silent
`granted-grace` (PT5M) later it is settled (at once without a serving connection): a target that
redialled since is nudged again; one whose runner ignored the nudge on the connection still serving
is quarantined first (`ignoredItsGrant`, the lease recorded on its row as `unstarted_lease_*`, which
the gating `starts` health check holds for `healthcheck.starts.cooloff`); then the lease is QUEUED
with `avoid_target_id` set (no work key, `LEASE_REQUEUED`) or FAILED (`Leases.failUnstarted`,
`LEASE_GRANTED_DEADLINE`). RUNNING WORKSPACE,
DESK and AGENT leases are left alone however long the target is away: their containers hold agent sessions
that outlive a network outage, and FAILED would have the returning runner remove them. An end of a GRANTED or
RUNNING lease whose target holds no connection is ENDED at once, never ENDING: no runner is there to
report the container gone.

**A target offline past the grace gives up its release work** (qits-3962, `OfflineTargets`). A
target without a connection for `qits.system.targets.offline-grace` (PT3M) loses each release work
volume it holds (`work_volume.lost_at`, a `lost_work_volume` row per volume left on the node), ENDs
every live lease of that work and every RELEASE or IMAGE_BUILD lease on it but its preparer, and
FAILs the RUNNING commands of that work. A hold or a lease of lost work answers 409
`WORK_VOLUME_LOST`; the owner's purge deletes a lost row at once, whatever its leases, so its next
hold lands on an online target. `purgesOf` carries the lost volumes, so the returning runner removes
them, and `onVolumes` reaps their rows. Lost rows count nowhere in placement. A volume's name is
derived from work key and target, so a hold skips a target still holding a lost row of that key,
and `purgesOf` never names a volume a live row holds: never purge a volume in use. `OfflineTargetsTest`
holds it.

**A purge is refused only while a placed lease holds the volume** (qits-3212). `WorkVolumes.IN_USE`
— GRANTED, RUNNING, EXITED, FAILED, ENDING — is the one list both purges check; a QUEUED lease of the
same work waits on the mark (`TargetAllocation`'s `VOLUME_PURGING` detail) and is placed afresh once
the row is reaped. The operator's doors on `WorkVolumeController` (`GET /work-volumes`, `DELETE
/work-volumes/{ownerApp}/{workKey}`) take the operator roles, and the purge writes a
`WORK_VOLUME_PURGE` `target_audit` row for every call, refused ones included, like an operator's end.

**Connected means heard from, not merely a socket open** (qits-2944). A sleeping machine sends no
FIN, so its socket stayed open here ~16 minutes and the target read as connected: its lease's end
went ENDING and the deadline quarantined it. `TargetRegistry.closeSilent(Instant)` drops every
connection with no frame for `qits.system.targets.silence-limit` (PT1M; heartbeats are 10 s) — out
of the registry first (`onClose`), then closed `SILENT` — on a `silence-check-interval` tick (24h in
the suite, which calls it with its own clock, `LeaseEndingDisconnectTest`). A frame on a dropped
session is ignored.

**`connected` means takes new leases; `connectionState` says why not** (qits-3630). A runner told
to upgrade drains: online, running its leases, granted nothing, so `connected` is false. The target
view's `connectionState` (`TargetRegistry.connection`) reads it UPGRADING, with `upgradingFrom`,
`upgradingTo` and `upgradingSince`, not DISCONNECTED; `TargetConnectionChanged` is published on each
change of that state and carries it. Allocation and every other API keep reading `connected`.

**Docker on a target is a request/answer pair on the runner socket, and every call is audited**
(epic qits-1621). `runner/TargetDocker` sends `Docker` and waits on a future keyed by `requestId`
that the socket's `DockerResult` dispatch completes — only for the target it went to; the REST
worker thread blocks, the socket's frame handler never does. `api/DockerDoor` writes the
`target_audit` row (`DOCKER_<OP>`) BEFORE answering, for refusals, timeouts and an unknown target
too, and maps the status (OK 200, NOT_FOUND 404, REFUSED 403, FAILED 502, timeout 504, not
connected 409). Inspect and listing JSON go through `control/DockerRedaction` and are never passed
through unparsed: an OK answer that is not JSON is a 502. The suite's wait is PT3S
(`qits.system.targets.docker.timeout` in the test `application.properties`), so a 504 test costs 3 s,
not 30.

**The estate is the whole desired state, and only a successful read is sent.** The runner removes
whatever an estate does not list, so a lease read that failed sends nothing. `workVolume` on the wire
is the WORK KEY (the runner derives `qits-system-runner-work-<workKey>-<id8>`); `purges` and
`inventory.volumes` are full names; an adopted lease carries `adopt` for its whole life. An EXITED
lease stays `desired: RUNNING` (the runner never restarts one) until its owner ends it, which
makes it ENDED at once, never ENDING (qits-1813): its slot was freed at EXITED and may be granted
again, and ENDING occupies one. Unlisted, its container is removed by the runner.

**Every estate names the images its target keeps warm** (qits-1692). `events/SoftwareReleaseListener`
(durable, consumer id `system.targets.warm-images`) hands a `docker` `SoftwareRelease` whose
`packageName` is a `slot-images.<type>` value without its registry host to `control/WarmImages`,
which moves that type's `warm_image` row to `<slot image>:<version>`, forward only (versions
compared part by part as numbers). An estate carries `warmImages` for every type the target can
ever run (`SlotAllocator.canEverRun`: `T − Σ_{u≠t} r[u] > 0`), and a move pushes the estate of
every connected target that can run the type. The pinned protocol jar's `Estate` carries
`warmImages` and `workVolumes`, and its `SlotType` RELEASE (qits-3408): `TargetFrames.encodeEstate`
is the jar's own encoding, with nothing added by hand.

**The login probe's image is chosen from the leases, never a `:latest`** (`runner/ProbeImages`):
the newest non-ENDED WORKSPACE lease's image (QUEUED counts), else the newest DESK lease's, else the newest AGENT lease's, else
`qits.system.targets.probe-image` when set, else none. The runner reads it from every `ack` and
probes at once, so `TargetRegistry.probeImageMayHaveChanged` (after every allocation pass) re-acks a
serving connection whose ack named another image. The login commands name the image last acked.

**The node mirror is three options on the row, and the ack carries them** (qits-3003, qits-3004,
qits-3005). `target.git_mirror` (V18), `target.artifacts_mirror` (V20) and `target.image_mirror`
(V21) are on only while `node_mirror_client_id`/`_secret` hold the ONE `node-mirror` client all
share, which `TargetController.mirrorOptions` commissions BEFORE the patch's transaction when the
first option turns on (`Targets.patch` with a `MirrorOptions`; `Targets.setMirrors` keeps the client
while any is on and answers the clients to give back after the commit: the one the row held when all
ended off, or one a racing on did not keep). A refused patch gives its fresh client back; delete gives the row's back;
`TargetCommissionReconcile` reaps any other, sparing a target whose commission is in flight
(`TargetRunnerCommissioner.commissioningNodeMirror`). `TargetRegistry.nodeMirror` builds the ack's
`nodeMirror` from the row, the image and `TargetAddresses`' githost, events, projects and token urls,
plus the registry url while artifacts or images is on (shared), the mirror url while artifacts is
and the image mirror url while images is — off when every option, the client or the public domain is
missing, never off for a quarantine. Each option has its own reset generation (V19 git, V20
artifacts, V21 images) and `Targets.NODE_MIRRORS` is the list a reset accepts. The
image is `qits.system.targets.node-mirror-image` when a deployment overrides it, else the registry's
`qits/qits-mirror-node` at `MirrorNodeImage.VERSION` from the pinned qits-mirror-node-image jar
(qits-3010), which the maintenance bump moves. A moved option
goes to `TargetPresence.nodeMirrorChanged` after the commit: a re-ack, no estate, no pass. The secret
is read only there; `NodeMirror.toString` and every view leave it out.

**A missing or dead sign-in files its own issue** (`issues/LoginIssues`, qits-2904). The one write
this module makes outside its own store and its runners: an ISSUE at qits-projects (`POST
/projects/api/work`, resolved by `POST …/work/{id}/status`), with the `qits` client bearer
(`qits:system`, the door qits-2803 opened to a platform service). A case is a registered, connected
target that can ever run WORKSPACE, DESK or AGENT (`SlotAllocator.canEverRun`, its maximum not 0)
reading ABSENT for a harness in `login-issues.harnesses` (default `claude` only: kimi reads ABSENT
everywhere and nothing runs it), or qits-egress's claude login held and dead (`GET
/egress/api/claude-credential`: not usable, or a `lastRefreshError` — exactly what the runner reads
as claude ABSENT on every handed-over target, qits-2665). The egress case is ONE issue naming one
connected target to sign in on, and no target's own claude issue opens while it lasts, nor while
qits-egress cannot be asked and its issue is open. `login_issue` (V17) holds one open row per
`(subject, harness)`, its partial unique index the guard; the text is at most 280 characters and
ends with `qits targets sign-in --target <name> --harness <harness>` whole (`LoginIssueTextTest`).
A case is confirmed before it is filed (qits-2975), since one transient ABSENT probe or one failed
egress refresh used to file an issue that resolved itself five minutes later: the first pass that
wants it only records a sighting, in memory, and it is filed once it still holds
`login-issues.confirm` (PT10M) later — for a target on a probe whose `loginCheckedAt` is that much
newer than the first sighted (a newer reading, not time passing on the same one), for qits-egress on
a pass that much later. A pass that no longer wants the case drops the sighting; a restart only
delays a real filing by `confirm`. It resolves unconfirmed, on the first PRESENT (or usable egress
login), a deleted target, or a target that no longer runs those leases. A pass is nudged by a login
change and ticks every `login-issues.sweep` (PT5M) to retry; nothing ticks in test mode, where
`LoginIssuesTest` drives `sweep(Instant)` on pass times of its own with `FakeLoginIssueDesk` and
`FakeEgressClaudeLogin`, and `LoginIssueDoorsTest` holds the two HTTP doors to a JDK HttpServer.

**The wire is the protocol jars', never spelled here.** `TargetFrames` bolts Jackson onto
qits-runner-protocol's `RunnerCodec` and qits-system-runner-protocol's `SystemRunnerCodec`; the
runner version every `hello` is held to is `SystemRunnerBinary.VERSION` (root pom
`qits.system-runner-protocol.version`) unless `qits.system.targets.runner-version-override` is set.

**A sign-in is in memory and bound to the connection that started it** (`runner/TargetSignIns`,
qits-1593). This service is one process and holds every runner socket itself, so there is no other
instance to route to. The code and the cancel go to that session only; its close FAILS a sign-in that
has not settled; a runner's `signInProgress` moves only a sign-in of its own target and never its
harness. The code is relayed, never kept and never logged.

**Every write is its own transaction, and nothing holds one across the network.** `Targets`,
`Leases` and `WorkVolumes` each run `QuarkusTransaction.requiringNew()`; events go out on
`TargetEvents`' own thread after the commit, pushes on the registry's, allocation passes on the
allocator's (coalesced, serialised).

**Tests run on zonky's embedded postgres**, `service/src/test/java/.../testdb/EmbeddedPg`, handed to
every `@QuarkusTest` by `EmbeddedPgConfigSource` for both datasources (`system`, `eventstream`), and
to the packaged ITs by `PackagedSurfaceIT.PackagedUnderTarget`. qits-idp is `targets/IdpStub`, a JDK
HttpServer in qits-idp's shapes; a runner is `targets/FakeTargetRunner`, a real WebSocket speaking the
protocol jar's frames; the bearers a consumer sends are `targets/ContractBearers` (copied from
qits-ci). Still no mocks.

## Docker

**Every call goes through `DockerCli`, and every argv is qits-containers-driver's** (qits-2211).
`DockerArgv`, `SwarmArgv` and `InteractiveArgv` in the library build every command line, and
`DockerCli` runs the captured ones through the library's `ContainerProcess` — the same bounded
capture, deadline and kill-and-reap on interrupt as every other component that talks to docker.
This service keeps no argv builder and no process runner of its own; a docker CLI fix lands in the
library once. What stays here is this service's: `DockerCli`'s configuration, its `DOCKER_CONFIG`
decision (`DockerClientConfig.environment`) and the failure mapping below; the terminal spec
(`terminal/TerminalContainers` — the glances name, the `qits.system.*` labels, `TERM`, the sandbox
options); and the PTY host (`TerminalProcesses`, `ForeignPty`), which the library does not have.
The builders are pure functions asserted element for element in the library's own suite, and the
argv IS the sandbox, so here the proof is `service/src/test/resources/fake-docker/docker`: it
matches on the whole argv, and it did not change when the builders moved.

**A failed call is a 503 carrying docker's own last words. Never a 404, never an empty list.** A
read that could not reach the daemon knows nothing. The three failures an operator actually meets —
socket not mounted, group not added, node is not a manager — all arrive as a non-zero exit with one
clear sentence, and passing that sentence through is worth more than anything this service could
invent. A missing binary is `ContainerProcess`'s exit -1 with the `IOException`'s message, the same
503. The two callers that must tell "docker said no" from "docker could not be asked" use
`attempt` and match on docker's wording; they are `SwarmReads.inspectOne` and `NodeReads`. The
others use `attempt` to retry rather than to match, each an `ls` for ids and then ONE `inspect
--format` over all of them, which fails as a whole when an object is removed in between, so the pair
runs once more before the 503 (a timeout is not retried): `SwarmReads.secrets`' usage pair (`service
ls -q`, then `service inspect`, qits-2350), whose template prints each service's name and secret
references only, so no env value reaches even the process output; and the secrets and configs list
rows (`secret ls`/`config ls --format '{{.ID}}'`, then `secret inspect`/`config inspect` with
`SECRET_ROW`/`CONFIG_ROW`, qits-2487), because the `ls` formatter prints a date only as an age
(`"2 months ago"`) and an inspect is where the RFC 3339 instants are. `CONFIG_ROW` never names
`.Spec.Data`, and a secret's document has no value to print.

**Two checkpoints on every caller string, and neither is trusted alone.** `docker/CallerValues`
checks first and answers a refusal as this service's 400 (`not a valid <what>: …`); the library's
`ContainersIdentifiers.requireReference` belts the same value again inside the argv builder, where a
refusal is an `IllegalArgumentException`. The shape itself is the library's. What they are really
for is the element boundaries a value could forge — a leading `-` read as an option, a `:` moving a
mount's fields. `SwarmArgv.servicePs` does not belt its reference, so `SwarmReads.service` checks
before either call.

**The exec target is resolved, not passed through.** `NodeReads.requireRunningContainer` hands the
reference to the daemon and keeps only the canonical 64-hex id it printed;
`ContainersIdentifiers.requireFullId` in `InteractiveArgv.exec` is the belt that makes bypassing it
fail.

**Never add a captured call without a timeout and a bound.** Both are required parameters of
`ContainerProcess.run` on purpose: a convenience overload is the regression.

## Parsers

**Fixtures are real captures, and a new field needs a new capture.** `system/src/test/resources/
fixtures/README.md` says which files are captured and which are hand-written because this host
has no swarm configs or secrets. A parser written from docker's API documentation rather than from its CLI
output reads field names that are not there.

**Every field is optional.** Docker renames and drops columns between releases, and one absent
field must cost one blank value, not a panel. `Json` is where that tolerance lives; nothing else
should be reaching into a `JsonNode` by hand.

**Wire names are the CLIENT's vocabulary, not docker's.** `hostname` not `Name`, `os` not
`OperatingSystem`, `dockerVersion` not `ServerVersion`. The parser is where the two meet, and that
is the only place they should.

**Environment values never leave this service.** `Json.envKeys` is the only way an `Env` array is
read, and two tests assert that the fixtures' scrubbed secret marker reaches no record. If a future
detail view needs more of a container, it still does not need this.

## The terminal subsystem

**It is copied from qits-projects-service, incident and all.** `ForeignPty`, its reachability
metadata and `TerminalProcesses.terminalProcess` are that repository's, and the comment on the last
one is the production outage it was written for: `ProcessBuilder`'s file redirects are opened by the
CALLING process, and a session leader opening a pts adopts it as its controlling terminal. Do not simplify
that launch. `HangupImmunity` is the backstop under it.

**The reader is a PLATFORM thread, not a virtual one.** The read is a blocking FFM downcall, which
pins its carrier for the life of the session.

**One stateful decoder per session.** A multi-byte character straddles a 4 KiB read boundary about
once a second when a full-screen program is drawing; decoding each read on its own turns every one
of them into a replacement character that never heals. Replay decodes the ring snapshot separately —
feeding the live decoder the scrollback would corrupt both.

**Create is separate from attach, and the linger window is armed at CREATION.** A POST whose browser
never connects must not leave a container running with nothing pointing at it.

**Glances stops when the last viewer leaves; a shell does not.** The last detach arms
`terminals.glances-linger` (3s) for GLANCES and `terminals.linger` (60s) for EXEC. A host monitor
holds nothing worth coming back to, so navigating away from the Overview must stop it — but not
instantly: a reload closes and reopens the socket within a second or two, and the session is shared.
The CREATION window stays the long one for both, because nobody has attached yet.

**Ending a glances session is two acts.** `--rm` fires when the CONTAINER exits; killing the CLI
attached to it is not that. The second act is `docker rm -f` by the name `TerminalContainers` derived
from the session id, and the boot sweep is what catches the ones a killed service left behind.

**The sweep filters on the owner label's VALUE.** Two platforms can share one docker daemon, and a
sweep that reaped every `qits.system.owner` container would kill the other platform's live terminals
on every restart of this one.

## The wire

**Anything returned as `Response.entity(...)` is invisible to the build-time Jackson analysis**,
which is what `api/ApiWireReflection` exists for — including nested records, which registering the
outer one does not reach. A new response type joins that list in the commit that adds it; the
failure is a 500 in the native binary while every JVM test stays green. The targets module's
response types are registered on their own controllers' `@RegisterForReflection`, beside them.

**`{"message": "…"}` and nothing else**, plus `"code"` on a refusal a client branches on
(`NODE_REMOTE`, and the targets module's `TargetRefusal` codes: `RESERVATIONS_EXCEED_TOTAL`,
`SLOTS_EXCEED_MEMORY`,
`TARGET_BUSY`, `TARGET_UNAVAILABLE`, `LEASE_EXISTS`, `SLOT_TYPE_NOT_YOURS`, `NOT_A_TENANT`,
`NOT_YOUR_LEASE`, `IMAGE_NOT_ALLOWED`, `ENV_KEY_NOT_ALLOWED`, `WORK_VOLUME_IN_USE`,
`SIGN_IN_RUNNING`, `SIGN_IN_NOT_FOUND`, `SIGN_IN_NOT_AWAITING_CODE`, `DOCKER_REFUSED`,
`DOCKER_FAILED`, `DOCKER_TIMEOUT`, …). One
exception mapper, so two routes failing for the same reason cannot answer differently.

**The WebSocket path is a literal.** `@WebSocket` does not follow `quarkus.rest.path`, so
`/system/api/terminals/{id}` is spelled in `TerminalSocket.PATH_PREFIX` and moves with that key by
hand. `TerminalView` builds `socketPath` from the same constant so the client never spells it twice.
The target runner socket is the protocol jar's `SystemRunnerProtocol.SOCKET_PATH`,
`/system/targets/socket`, which `TargetAddresses` hands a runner from the same constant.

## Tests

**No mocks.** The suite substitutes the docker BINARY, not a class: `qits.system.docker.binary`
points at `service/src/test/resources/fake-docker/docker`, which answers the reads in docker's exact
shapes, refuses an unknown container in docker's own words, and turns `run -it`/`exec -it` into a
real echo loop. Everything between the HTTP request and that child is the shipped code, including a
real pseudo-terminal.

**`FakeDockerConfigSource` is a config source rather than a per-test profile** so nobody can forget
it and silently run against the developer's real docker.

**A test must leave no session behind.** Each terminal is a PTY and a child; the `@AfterEach` in the
terminal suites ends every one.

**`PackagedSurfaceIT` is the only proof of three things**: the FFM metadata and the run-time
initialisation of `ForeignPty`, `setsid` being present in the runtime image, and the client being
served with a matching `<base href>`. Run it with `-DskipITs=false`, or with `-Dnative`, which flips
the flag itself.

**The packaged ITs are the only places the OIDC tenant is ever ON.** The shipped tenant is gated on
`qits.auth.machine.required`, which every surefire suite here leaves false, so the whole
`quarkus.oidc.*` block runs nowhere else. `stories/support/StoryProfile` turns the gate on, and
`PackagedSurfaceIT.PackagedWithIdp` turns the tenant on with the gate off. Their far side is
qits-service-mock's `MockIdp`, which serves a real JWKS for a generated keypair, mints tokens against
it and records what it answered.

**No test uses forward-auth (epic qits-543, qits-1371).** `X-Qits-User` / `X-Qits-Roles` and the
`%test` dev user leave qits-auth-core with qits-1338, and the suite already runs without them: the
test config blanks the dev user and renames the forward headers (`%test.qits.auth.forward.*` in
`service/src/test/resources/application.properties`, which go with qits-1338). A `@QuarkusTest`
with one caller names it with `@TestSecurity` and the roles it means; one with several callers in a
method sends each one's bearer from `ContractBearers.bearer(subject, roles...)`, which the suite's
`ContractBearers` augmentor turns into that identity. The packaged ITs send `MockIdp` bearers, for a
person (`qits:admin`) as for a machine (`qits:system`).

**Dev mode needs a bearer.** The `%dev` dev user goes with qits-1338, and `%dev` keeps the OIDC
tenant off, so `quarkus:dev` answers 401 until the tenant is pointed at an idp
(`-Dquarkus.oidc.tenant-enabled=true -Dquarkus.oidc.auth-server-url=...`); then call it with a
person's token, for example `curl -H "Authorization: Bearer $(qits-token qits-platform)" ...`, or
through the `qits` CLI.

**Never run two native builds on this platform's host at once.** They OOM a 16 GB machine and take
it down with them.

## The story catalogue

**Seven `@UserStory` methods over four `@QuarkusIntegrationTest` classes**, emitting
`service/target/userstories/` and published by the verify half of the release-request phase
(`.config/qits/release.yml` declares the `java-service` archetype and overrides no slot), once per
release-request fold, as `@userflows/qits-system-platform-service` — the repository's own name,
which is what `userflows: true` means. That half **gates**, like every step of the composed
pipeline: a red story is a red verdict for the whole fold and holds it at the release gate, and
there is no per-step exemption to declare — qits-ci refuses one. `skipITs` stays true and the
pipeline names the classes; a new story class joins `.config/qits/userflow-stories` — one class name
per line, which the archetype turns into `-Dit.test` — **in the same commit**, or it is silently
never run.

    api/TokenValidationBootstrapIT      authentication  the packaged boot: the JWKS fetch, the boot
                                                        sweep, a peer's bearer, and a stranger's
    stories/host/HostOverviewIT         the host        the machine, its node, and the swarm — and
                                                        never an env value or a secret
    stories/terminals/TerminalRefusalIT terminals       who may hold a shell here, and what a refused
                                                        one costs the daemon (nothing)
    stories/terminals/TerminalSessionIT terminals       a real shell on a real PTY, and the host
                                                        monitor's two-act ending

**One `StoryProfile` for the whole catalogue, and that is the point of it.** Every class carries
`@TestProfile(StoryProfile.class)`, so failsafe launches the fast-jar **once**: one boot, one
terminal registry, one docker recording. A second profile would be a second process whose startup
traffic landed in whichever diagram happened to be open.

**Order is load-bearing, not tidiness.** A cumulative source is attributed by a cursor, so
pre-story traffic — the startup JWKS fetch and the boot sweep's two docker calls — lands in
whichever story drains FIRST. `@UserflowRunsAfter(TokenValidationBootstrapIT.class)` on every other
story is what keeps that the story it belongs to (`UserflowClassOrderer` is registered as junit's
secondary orderer in the test `application.properties`; a local `junit-platform.properties` hard-fails
surefire). Run a later class on its own and its first story inherits those calls and fails its edge
count — loudly, which is the right way for that assumption to break.

**The diagram is observed, never narrated.** `Interactions.happened()` was removed from the framework
in 2026.829 and there is nothing to replace it with. Four passive feeds and one declaration:

- **`NetworkTaps.restAssured("qits-platform-system")`** — the framework SHIPS the tap now; the
  per-repo `StoryNetworkFilter` copy was deleted in the commit that added the catalogue. It turns
  every RestAssured request into `<actor> -> qits-platform-system` labelled with the status this
  service answered, skipping any path with a `/q/` segment — the probe root here is `/system/q`, so
  the default is right without an override. It is idempotent per service name, which is why every
  story class installs it from its own `@BeforeAll` and nothing is drawn twice. A story sets
  `NetworkCapture.actor(...)` **before** each call, because a tap sees a request and never a role.
- **`MockIdp`'s request log**, a cumulative `NetworkCapture.source`, for the startup JWKS fetch.
- **`stories/support/StoryDocker`**, also cumulative, for every docker call — and this is where the
  wave-5 shape changed. The docker hop is no longer declared, because it is genuinely observable:
  `ContainerProcess` spawns the CLI and reads its pipes, so `StoryDocker` STAGES the shipped
  `fake-docker/docker` script into `target/story-docker/` and points the launched artifact there.
  The copy is the point — `target/test-classes/fake-docker/` is written by the whole surefire suite,
  which finishes before failsafe starts, so a recording read from there would open with several
  hundred calls belonging to unit tests. The staged log is written by exactly one process, from its
  first boot call onwards, which is why the source is registered at **zero with no floor**.
- **The terminal socket**, instrumented at its own call sites in `stories/support/StoryTerminal`:
  the dial as one `socket` edge, each frame as an `event` edge in the direction it was pushed. Every
  observation there is synchronous **on the story thread** — a listener callback would read whatever
  actor is current when the frame lands, which is a different story's. A refusal is recorded in the
  catch block, so a "refused" arrow can never be drawn for a handshake that was allowed.

**The one declared edge is the socket BEHIND the CLI**, `docker -> the host's docker daemon`. That is
what `Network.declare` is for: no port to sit in front of, no request log that is the daemon's rather
than the fixture's. Everything on this side of it is evidence.

**A label is a summary, not an argv.** `StoryDocker.summarize` reduces a command line to
`info`, `system df`, `exec -it {digest} sh`, and appends the exit code as ` -> 0` — the shape an
HTTP label's status has, because it is the same half of the evidence. The whole argv would move the
`networkHash` on every run (a terminal argv carries `QITS_SYSTEM_SESSION=<uuid>`, a glances argv a
`--name` derived from it) and a Go `--format` template's braces are mermaid syntax. The argv is
still assertable in full through `StoryDocker.argvOf`, which is where the sandbox claims live — the
diagram carries summaries, a claim about a flag reads the argv.

**The absences are the paying assertions.** `assertEdgeCount` on every story, `assertNoEdgesTo`
(`docker`, the daemon, the idp) where the title is a claim about what did NOT happen, and
`assertNotLeaked` for every minted bearer and every generated session id. An absence is a step and
never an edge.

**The linger reaper is deliberately not exercised, and that is a stated gap.** Both windows keep
their shipped values (60s, 3s) — the surefire `application.properties` shortens them and
`StoryProfile` does not. A story that waited out a window would be indistinguishable from a story
that hung, and a session reaped by a timer would put its `docker rm -f` in whichever diagram was
open when it fired. Every terminal story ends its own session; `TerminalLingerTest` keeps that
coverage.

**The fake terminal's resize handling was wrong, and a story is what found it.** The loop used to
read "a read interrupted by a signal returns above 128; anything else is end of input", which is
bash's behaviour and not dash's: dash answers 1 for both. The session therefore ended silently on
the line after every resize — with the new size already printed, so `TerminalSocketTest`'s resize
test, which waits for the size and then stops, passed anyway. The trap sets a flag now. The general
lesson is the one worth keeping: a fixture assertion that stops at the moment of interest cannot
see what the moment after it destroyed.

