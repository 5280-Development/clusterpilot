package io.github.fifty280.cluster.pilot.gen.dto;

/**
 * REQ-910 — outcome of a generator mutation (expose, create): the API kind
 * produced, its namespace and name, and a kubectl-style summary (e.g.
 * {@code "deployment.apps/web created"}).
 */
public record GeneratorResult(String kind, String namespace, String name, String message) {}
