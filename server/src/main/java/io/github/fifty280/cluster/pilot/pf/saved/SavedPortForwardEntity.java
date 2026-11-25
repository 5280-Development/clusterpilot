package io.github.fifty280.cluster.pilot.pf.saved;

import io.github.fifty280.cluster.pilot.pf.saved.SavedPortForwardConfig.Kind;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;

/**
 * REQ-206.1 — hosted-mode persistence row for one saved port-forward
 * configuration. Owner-namespaced like {@code UserKubeconfigEntity}: the
 * {@code owner} column carries the authenticated principal, every query is
 * owner-scoped, and {@code (owner, name)} is unique — the same record shape
 * the local JSON store keeps in memory. No credential material is stored:
 * {@code context} is only the name of a kubeconfig context.
 */
@Entity
@Table(
    name = "saved_port_forwards",
    uniqueConstraints =
        @UniqueConstraint(name = "uq_saved_pf_owner_name", columnNames = {"owner", "name"}))
public class SavedPortForwardEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  /** Authenticated principal name owning this record. */
  @Column(nullable = false)
  private String owner;

  /** User-chosen label — unique within the owner's namespace. */
  @Column(nullable = false)
  private String name;

  /** Kubeconfig context the saved tunnel targets — data, not a key. */
  @Column(nullable = false)
  private String context;

  /** What {@link #target} names: {@code POD}, {@code SERVICE}, or {@code WORKLOAD}. */
  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private Kind kind;

  @Column(nullable = false)
  private String namespace;

  @Column(nullable = false)
  private String target;

  @Column(nullable = false)
  private int remotePort;

  /** Preferred loopback port; {@code null} means ephemeral pick at open time. */
  private Integer localPort;

  @Column(nullable = false)
  private Instant createdAt;

  protected SavedPortForwardEntity() {}

  public SavedPortForwardEntity(
      String owner,
      String name,
      String context,
      Kind kind,
      String namespace,
      String target,
      int remotePort,
      Integer localPort,
      Instant createdAt) {
    this.owner = owner;
    this.name = name;
    this.context = context;
    this.kind = kind;
    this.namespace = namespace;
    this.target = target;
    this.remotePort = remotePort;
    this.localPort = localPort;
    this.createdAt = createdAt;
  }

  public Long getId() {
    return id;
  }

  public String getOwner() {
    return owner;
  }

  public String getName() {
    return name;
  }

  public String getContext() {
    return context;
  }

  public Kind getKind() {
    return kind;
  }

  public String getNamespace() {
    return namespace;
  }

  public String getTarget() {
    return target;
  }

  public int getRemotePort() {
    return remotePort;
  }

  public Integer getLocalPort() {
    return localPort;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }
}
