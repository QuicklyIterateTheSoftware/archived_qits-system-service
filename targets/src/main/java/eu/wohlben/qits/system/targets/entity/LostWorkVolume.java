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
 * A work volume left on a target that went offline (qits-3962). Its {@link WorkVolume} row was
 * lost and may be held again elsewhere; this row keeps the volume on the offline node, which the
 * node's estate carries as a purge. The row goes once the node's runner no longer reports the
 * volume.
 */
@Technical(
    reason =
        "Tombstone of a volume left on an offline node: the node's estate reads it as a purge, and"
            + " the work volume a person reads is the WorkVolume row.")
@Entity
@Table(name = "lost_work_volume")
@IdClass(LostWorkVolume.Key.class)
public class LostWorkVolume extends PanacheEntityBase {

  @Id
  @Column(name = "target_id", nullable = false)
  public UUID targetId;

  @Id
  @Column(name = "volume_name", nullable = false)
  public String volumeName;

  @Column(name = "owner_app", nullable = false)
  public String ownerApp;

  @Column(name = "work_key", nullable = false)
  public String workKey;

  @Column(name = "lost_at", nullable = false)
  public Instant lostAt;

  /** The composite key. */
  public static class Key implements Serializable {
    private static final long serialVersionUID = 1L;

    public UUID targetId;
    public String volumeName;

    public Key() {}

    public Key(UUID targetId, String volumeName) {
      this.targetId = targetId;
      this.volumeName = volumeName;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Key key
          && Objects.equals(targetId, key.targetId)
          && Objects.equals(volumeName, key.volumeName);
    }

    @Override
    public int hashCode() {
      return Objects.hash(targetId, volumeName);
    }
  }
}
