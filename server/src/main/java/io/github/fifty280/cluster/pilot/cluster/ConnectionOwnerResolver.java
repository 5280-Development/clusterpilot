package io.github.fifty280.cluster.pilot.cluster;

/**
 * REQ-014.6 — resolves which principal owns connections for the calling
 * thread. {@link ClusterConnectionManager} consults it on every
 * request-thread entry point ({@code connect}, {@code disconnect},
 * {@code session}, {@code connections}) so its {@code (owner, context)} keyed
 * connection map scopes lifecycle and reads to the caller.
 *
 * <p>Off-thread consumers (WS fan-out, informer callbacks) cannot call
 * {@link #current()} — there is no SecurityContext — and instead use the
 * explicit-owner overloads, carrying the owner captured at subscribe time.
 *
 * <p>Local mode installs a single-tenant implementation returning
 * {@link #LOCAL}; hosted mode resolves the authenticated principal name.
 */
public interface ConnectionOwnerResolver {

  /**
   * The synthetic owner every connection belongs to in single-user modes —
   * one namespace, preserving pre-scoping behavior.
   */
  String LOCAL = "local";

  /** Owning principal for the calling thread — never {@code null}. */
  String current();
}
