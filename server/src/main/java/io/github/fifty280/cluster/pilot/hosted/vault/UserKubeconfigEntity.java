package io.github.fifty280.cluster.pilot.hosted.vault;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * REQ-014.3 — a user's sealed kubeconfig. Only ciphertext + nonce + owner +
 * display metadata are persisted; the kubeconfig plaintext never touches the
 * database. Schema stays Postgres-compatible (identity id, bytea-compatible
 * {@code @Lob} ciphertext).
 */
@Entity
@Table(name = "user_kubeconfigs")
public class UserKubeconfigEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  /** Authenticated principal name owning this record. */
  @Column(nullable = false)
  private String owner;

  /** User-supplied display name for the uploaded kubeconfig. */
  @Column(nullable = false)
  private String name;

  /** Per-record GCM nonce ({@value CredentialVault#NONCE_LENGTH} bytes). */
  @Column(nullable = false, length = 16)
  private byte[] nonce;

  /** GCM ciphertext + auth tag; never plaintext. */
  @Lob
  @Column(nullable = false)
  private byte[] ciphertext;

  @Column(nullable = false)
  private Instant createdAt;

  protected UserKubeconfigEntity() {}

  public UserKubeconfigEntity(
      String owner, String name, byte[] nonce, byte[] ciphertext, Instant createdAt) {
    this.owner = owner;
    this.name = name;
    this.nonce = nonce;
    this.ciphertext = ciphertext;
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

  public byte[] getNonce() {
    return nonce;
  }

  public byte[] getCiphertext() {
    return ciphertext;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }
}
