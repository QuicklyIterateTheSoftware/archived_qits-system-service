package eu.wohlben.qits.system.targets.control;

import eu.wohlben.qits.system.targets.runner.TargetAddresses;
import io.smallrye.config.ConfigMapping;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Every {@code qits.system.targets.*} key, defaulted in this jar's {@code
 * META-INF/microprofile-config.properties}, which says what each one is for.
 */
@ConfigMapping(prefix = "qits.system.targets")
public interface TargetsConfig {

  /**
   * {@code <application>} → the slot type it may lease ({@code CI}, {@code WORKSPACE}, {@code
   * DESK}, {@code AGENT}, {@code RELEASE}).
   */
  Map<String, String> tenants();

  /** The {@code <environment>-} prefix stripped from a caller's client id. */
  String environment();

  /** {@code ci|workspace|desk|agent|release} → the prefix a lease's {@code spec.image} must start with. */
  Map<String, String> slotImages();

  /** The login probe's image when no WORKSPACE, DESK or AGENT lease names one; see {@code ProbeImages}. */
  Optional<String> probeImage();

  /**
   * An override of the node mirror's image (qits-3003), a full reference {@code
   * registry.qits.<d>/qits/qits-mirror-node:<version>}, which an {@code ack} names for a target with
   * {@code gitMirror} on. Unset or blank is the pinned image at {@code MirrorNodeImage.VERSION}
   * (qits-3010); see {@code TargetRegistry#nodeMirror}.
   */
  Optional<String> nodeMirrorImage();

  /** The platform's public domain; blank or dotless is none. */
  Optional<String> domain();

  /** The wss base a runner's socket url is composed on. */
  String publicUrl();

  /**
   * qits-network-access-service's own base, filled into the runner-toolkit install script's
   * {@code {{NETWORK_ACCESS_URL}}} placeholder (qits-1977); blank is "this deployment has no
   * private network to join". {@link TargetAddresses#networkAccessUrl()} is the value to read —
   * it is blank whenever there is no public domain, even if this key resolves to something, since
   * the key embeds {@code QITS_DOMAIN} the same way {@link #domain()} does.
   */
  Optional<String> networkAccessUrl();

  RegistryMirrors registryMirrors();

  Optional<String> runnerVersionOverride();

  Duration reconnectGrace();

  /**
   * How long a target may be without a connection before it is offline (qits-3962, {@link
   * OfflineTargets}): its release volumes are lost and its release leases ENDED.
   */
  Duration offlineGrace();

  /** How often the targets are judged against {@link #offlineGrace}. */
  String offlineCheckInterval();

  /**
   * How long a runner connection may send no frame before it is dropped as silent (qits-2944): a
   * sleeping machine's socket otherwise stays open until TCP gives up.
   */
  Duration silenceLimit();

  /** How often the runner connections are judged against {@link #silenceLimit}. */
  String silenceCheckInterval();

  String commissionReconcileInterval();

  Duration estateInterval();

  /**
   * The memory a target keeps for itself (qits-2362), a docker size: a target's lease capacity is
   * its reported memory less this.
   */
  String nodeMemoryReserve();

  Healthcheck healthcheck();

  Dialback dialback();

  Idp idp();

  Docker docker();

  /** The issues filed when a harness sign-in is missing or dead (qits-2904, {@code issues/}). */
  LoginIssues loginIssues();

  /** The RELEASE slot type's settings (qits-3371). */
  Release release();

  /** The RELEASE slot type's settings (qits-3371). */
  interface Release {
    /**
     * The memory limit of an IMAGE_BUILD lease's client container (qits-3886), and what a release
     * request opened on a target is expected to need first, for its checkout (qits-3950: {@code
     * TargetAllocation.pendingReleaseInTransaction}). A docker size.
     */
    String checkoutMemory();

    /**
     * The memory limit of a RELEASE lease at 0 MB, a request container or a preparer with no
     * command running (qits-3950), and what it holds of the release memory then. Its owner grows
     * it for each command and gives it back after. A docker size.
     */
    @io.smallrye.config.WithDefault("128m")
    String idleMemory();

    /**
     * How long a release volume no lease ever mounted counts toward its target's requests ahead
     * (qits-3950). Its first container is due well before; after this it stops counting, so a
     * request that never comes back cannot hold a target's place.
     */
    @io.smallrye.config.WithDefault("10m")
    Duration provisionGrace();

    /**
     * How long after its last command ended a release run still keeps its memory for its next step
     * (qits-3977). A run with no command running and none ended within this waits at a gate, for an
     * approval, or has ended: it keeps nothing, so it never holds back memory from runs that work.
     */
    @io.smallrye.config.WithDefault("60s")
    Duration keepGrace();

    /**
     * The release memory, in MB, of an IMAGE_BUILD lease that names none or 0 (qits-3886): what
     * its build is held to take of the target's shared builder and its release memory.
     */
    @io.smallrye.config.WithDefault("4000")
    int imageBuildMemory();

    /**
     * The CPU cores one release request's build is counted to use (qits-4005): a node is given at
     * most its cores over this many requests at once, and its release memory may lower that.
     */
    @io.smallrye.config.WithDefault("4")
    int coresPerBuild();

    /**
     * How many of the newest ended release requests size a request (qits-4016): their peaks, fleet
     * wide, give {@code release.estimate-percentile}; while fewer have ended, each missing one counts
     * at {@code release.image-build-memory}.
     */
    @io.smallrye.config.WithDefault("20")
    int estimateRequests();

    /**
     * The percentile, 1 to 100, of the ended requests' peaks that sizes a release request
     * (qits-4016): high enough that most requests fit, so a node is not given more than it builds.
     */
    @io.smallrye.config.WithDefault("75")
    int estimatePercentile();

    /**
     * How many commands one release preparer runs at once (qits-3601); one at a time for each
     * request all the same.
     */
    int preparerConcurrency();

    /** How often the standing release preparers are checked and kept (qits-3601). */
    java.time.Duration preparerCheck();
  }

  /** Sent to every runner in its {@code ack}. */
  interface RegistryMirrors {
    Optional<List<String>> registryHosts();

    Optional<List<String>> mirrorHosts();

    Optional<List<String>> upstreams();
  }

  interface Healthcheck {
    List<Duration> schedule();

    Duration timeout();

    String sweepInterval();

    /** The gating {@code starts} check (qits-3565). */
    Starts starts();

    /**
     * A target whose runner did not start a lease it was granted ({@code LeaseEndingDeadline},
     * qits-3565): the {@code starts} health check fails for {@code cooloff} after that lease was
     * settled.
     */
    interface Starts {
      Duration cooloff();
    }
  }

  /**
   * A target whose CI leases never dial back (qits-1809): {@code threshold} such ends in a row
   * quarantine it, and the {@code dialback} health check fails for {@code cooloff} after the newest.
   */
  interface Dialback {
    int threshold();

    Duration cooloff();
  }

  /** The Docker API's wait for a runner's {@code docker-result} ({@code runner/TargetDocker}). */
  interface Docker {
    /** How long a call waits for its answer. */
    Duration timeout();

    /** An exec waits its own {@code timeoutSeconds} plus this. */
    Duration execGrace();

    /**
     * How long a {@code DISK_USAGE} ({@code docker system df}) waits: the runner gives docker 120 s
     * of its own for it (qits-3677), so this is that plus a grace for the frame's round trip.
     */
    Duration diskUsageTimeout();
  }

  interface Idp {
    String url();

    Optional<String> clientId();

    Optional<String> clientSecret();

    Duration patience();

    Duration requestTimeout();
  }

  interface LoginIssues {
    /** The kill switch: false files and resolves nothing. */
    boolean enabled();

    /** The harnesses the platform depends on: only these get an issue. */
    List<String> harnesses();

    /** The project the issues are filed in, its slug or id. */
    String project();

    /** How often a pass runs besides the nudges, retrying what could not be filed or resolved. */
    Duration sweep();

    /**
     * How long a case must hold before it is filed (qits-2975): a target's ABSENT on a probe at
     * least this long after the probe that first read it, qits-egress's dead login on passes at
     * least this far apart. One transient reading files nothing.
     */
    Duration confirm();

    /** qits-projects' API base, {@code …/projects/api}. */
    String projectsUrl();

    /** qits-egress's API base, {@code …/egress/api}. */
    String egressUrl();
  }
}
