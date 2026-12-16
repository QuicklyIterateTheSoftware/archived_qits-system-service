package eu.wohlben.qits.system.targets.entity;

import eu.wohlben.qits.db.exposure.Technical;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The peak release memory of a release request whose work volume was purged (qits-4016): its
 * {@link WorkVolume#peakReleaseMemory}, kept after the volume row goes. The newest of these size a
 * release request for placement ({@code TargetAllocation#requestEstimateInTransaction}).
 */
@Technical(
    reason =
        "History placement reads to size a release request; the request itself is qits-release's,"
            + " and its live volume is the WorkVolume row.")
@Entity
@Table(name = "release_request_peak")
@IdClass(ReleaseRequestPeak.Key.class)
public class ReleaseRequestPeak extends PanacheEntityBase {

  @Id
  @Column(name = "owner_app", nullable = false)
  public String ownerApp;

  @Id
  @Column(name = "work_key", nullable = false)
  public String workKey;

  @Column(name = "target_id", nullable = false)
  public UUID targetId;

  /** The most release memory, in MB, one lease of the request held at once. */
  @Column(name = "peak_release_memory", nullable = false)
  public int peakReleaseMemory;

  /** When its work volume's purge was asked for: when the request ended. */
  @Column(name = "purged_at", nullable = false)
  public Instant purgedAt;

  /** The composite key. */
  public static class Key implements Serializable {
    private static final long serialVersionUID = 1L;

    public String ownerApp;
    public String workKey;

    public Key() {}

    public Key(String ownerApp, String workKey) {
      this.ownerApp = ownerApp;
      this.workKey = workKey;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Key key
          && Objects.equals(ownerApp, key.ownerApp)
          && Objects.equals(workKey, key.workKey);
    }

    @Override
    public int hashCode() {
      return Objects.hash(ownerApp, workKey);
    }
  }
}
