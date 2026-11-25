package io.github.fifty280.cluster.pilot.hosted.registry;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * REQ-014.5 — an admin-registered shared cluster. The kubeconfig is sealed
 * with the same {@link io.github.fifty280.cluster.pilot.hosted.vault.CredentialVault} as personal
 * vault entries: only ciphertext + nonce + metadata are persisted.
 *
 * <p>The access policy is two sets — {@code allowedSubjects} (principal names)
 * and {@code allowedGroups} (values matched against the caller's
 * {@code groups}/{@code roles} claims). Both stored as element collections on
 * join tables: plain JPA, Postgres-compatible, and nullable-never (empty set =
 * explicitly nobody).
 */
@Entity
@Table(name = "admin_clusters")
public class AdminClusterEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  /** Admin-supplied display name for the shared cluster. */
  @Column(nullable = false)
  private String name;

  /** Per-record GCM nonce ({@value io.github.fifty280.cluster.pilot.hosted.vault.CredentialVault#NONCE_LENGTH} bytes). */
  @Column(nullable = false, length = 16)
  private byte[] nonce;

  /** GCM ciphertext + auth tag; never plaintext. */
  @Lob
  @Column(nullable = false)
  private byte[] ciphertext;

  /** Principal names (JWT {@code sub} / OIDC subject) permitted to see this cluster. */
  @ElementCollection(fetch = FetchType.EAGER)
  @CollectionTable(name = "admin_cluster_subjects", joinColumns = @JoinColumn(name = "cluster_id"))
  @Column(name = "subject", nullable = false)
  private Set<String> allowedSubjects = new LinkedHashSet<>();

  /** {@code groups}/{@code roles} claim values permitted to see this cluster. */
  @ElementCollection(fetch = FetchType.EAGER)
  @CollectionTable(name = "admin_cluster_groups", joinColumns = @JoinColumn(name = "cluster_id"))
  @Column(name = "group_name", nullable = false)
  private Set<String> allowedGroups = new LinkedHashSet<>();

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private String createdBy;

  @Column(nullable = false)
  private Instant updatedAt;

  @Column(nullable = false)
  private String updatedBy;

  protected AdminClusterEntity() {}

  public AdminClusterEntity(
      String name,
      byte[] nonce,
      byte[] ciphertext,
      Set<String> allowedSubjects,
      Set<String> allowedGroups,
      Instant createdAt,
      String createdBy) {
    this.name = name;
    this.nonce = nonce;
    this.ciphertext = ciphertext;
    this.allowedSubjects = new LinkedHashSet<>(allowedSubjects);
    this.allowedGroups = new LinkedHashSet<>(allowedGroups);
    this.createdAt = createdAt;
    this.createdBy = createdBy;
    this.updatedAt = createdAt;
    this.updatedBy = createdBy;
  }

  public Long getId() {
    return id;
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public byte[] getNonce() {
    return nonce;
  }

  public byte[] getCiphertext() {
    return ciphertext;
  }

  /** Replaces the sealed kubeconfig material (credential rotation). */
  public void seal(byte[] nonce, byte[] ciphertext) {
    this.nonce = nonce;
    this.ciphertext = ciphertext;
  }

  public Set<String> getAllowedSubjects() {
    return allowedSubjects;
  }

  public void setAllowedSubjects(Set<String> allowedSubjects) {
    this.allowedSubjects = new LinkedHashSet<>(allowedSubjects);
  }

  public Set<String> getAllowedGroups() {
    return allowedGroups;
  }

  public void setAllowedGroups(Set<String> allowedGroups) {
    this.allowedGroups = new LinkedHashSet<>(allowedGroups);
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public String getCreatedBy() {
    return createdBy;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  public String getUpdatedBy() {
    return updatedBy;
  }

  public void touch(Instant at, String by) {
    this.updatedAt = at;
    this.updatedBy = by;
  }
}
