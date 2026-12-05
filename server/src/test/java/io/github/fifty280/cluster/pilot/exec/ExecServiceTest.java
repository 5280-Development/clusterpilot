package io.github.fifty280.cluster.pilot.exec;

import static io.github.fifty280.cluster.pilot.cluster.TestClusterSupport.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.fifty280.cluster.pilot.cluster.TestClusterSupport;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.github.fifty280.cluster.pilot.exec.ExecService.ExecKey;
import io.github.fifty280.cluster.pilot.exec.ExecService.ExecSession;
import io.github.fifty280.cluster.pilot.watch.SubscriptionAuthorizer;
import io.github.fifty280.cluster.pilot.watch.WatchHub;
import io.github.fifty280.cluster.pilot.watch.WsFrames;
import io.github.fifty280.cluster.pilot.watch.WsFrames.Subscription;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ContainerResource;
import io.fabric8.kubernetes.client.dsl.ExecListenable;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.TtyExecErrorChannelable;
import io.fabric8.kubernetes.client.dsl.TtyExecErrorable;
import io.fabric8.kubernetes.client.dsl.TtyExecOutputErrorable;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * REQ-102.1 — per-owner exec sessions and the unsubscribe-vs-open race.
 * {@code openExec} is a blocking remote open; a last-unsubscribe landing
 * inside that window must still kill the just-opened watch (the
 * {@code LogServiceTest} precedent).
 */
class ExecServiceTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private final ClusterConnectionManager connections = mock(ClusterConnectionManager.class);
  private final WatchHub hub = mock(WatchHub.class);
  private final SubscriptionAuthorizer authorizer = mock(SubscriptionAuthorizer.class);
  private final ClusterSession cluster =
      new ClusterSession("ctx", ProtectionState.OPEN, mock(KubernetesClient.class));

  private static final Subscription SUB =
      new Subscription(WsFrames.CHANNEL_EXEC, "ctx", "ns", "p1", Map.of("pod", "p1"));

  private void connectFor(String... owners) {
    for (String owner : owners) {
      when(connections.session(owner, "ctx")).thenReturn(Optional.of(cluster));
    }
  }

  @Test
  void two_owners_on_the_same_pod_get_independent_execs() {
    connectFor("alice", "bob");
    List<ExecWatch> opened = new CopyOnWriteArrayList<>();
    List<ExecWatch> closedWatches = new CopyOnWriteArrayList<>();
    ExecService service =
        new ExecService(connections, hub, authorizer) {
          @Override
          ExecWatch openExec(
              KubernetesClient client,
              String namespace,
              String pod,
              String container,
              String[] command) {
            ExecWatch watch = mock(ExecWatch.class);
            org.mockito.Mockito.doAnswer(
                    invocation -> {
                      closedWatches.add(watch);
                      return null;
                    })
                .when(watch)
                .close();
            opened.add(watch);
            return watch;
          }
        };
    try {
      service.retain("alice", SUB);
      service.retain("bob", SUB);
      await(
          "independent execs per owner",
          TIMEOUT,
          () -> opened.size() == 2 && service.sessionCount() == 2);

      // Releasing one owner's key kills exactly one exec — the two opens
      // race on the readers pool, so which list entry is alice's is
      // nondeterministic; the count is what proves independence.
      service.release("alice", SUB);
      await("one exec killed", TIMEOUT, () -> closedWatches.size() == 1);
      await("one session left", TIMEOUT, () -> service.sessionCount() == 1);

      service.release("bob", SUB);
      await("both execs killed", TIMEOUT, () -> closedWatches.size() == 2);
      await("no sessions left", TIMEOUT, () -> service.sessionCount() == 0);
    } finally {
      service.destroy();
    }
  }

  @Test
  void unsubscribe_during_exec_open_closes_the_just_opened_watch() throws Exception {
    connectFor("alice");
    CountDownLatch openInFlight = new CountDownLatch(1);
    CountDownLatch finishOpen = new CountDownLatch(1);
    ExecWatch watch = mock(ExecWatch.class);
    ExecService service =
        new ExecService(connections, hub, authorizer) {
          @Override
          ExecWatch openExec(
              KubernetesClient client,
              String namespace,
              String pod,
              String container,
              String[] command) {
            openInFlight.countDown();
            try {
              finishOpen.await(TestClusterSupport.timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            return watch;
          }
        };
    try {
      service.retain("alice", SUB);
      assertThat(openInFlight.await(TestClusterSupport.timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
          .as("starter reached the blocking exec open")
          .isTrue();

      // The last unsubscribe lands while the open is in flight: close() sees
      // no watch yet — the opening thread must dispose of it itself.
      service.release("alice", SUB);
      assertThat(service.sessionCount()).isZero();
      finishOpen.countDown();

      verify(watch, timeout(5000).times(1)).close();
    } finally {
      finishOpen.countDown();
      service.destroy();
    }
  }

  /**
   * The counter race: {@code release()}→{@code close()} lands while the
   * opening thread sits between the post-open bookkeeping steps (here parked
   * inside {@code getInput()} — after the watch is published, before the open
   * is counted). The open-exec count must settle at exactly zero — the
   * increment the opener applies on resuming must be compensated exactly
   * once, by whichever side observes it.
   */
  @Test
  void unsubscribe_during_post_open_bookkeeping_leaves_the_count_at_zero() throws Exception {
    connectFor("alice");
    CountDownLatch stdinRequested = new CountDownLatch(1);
    CountDownLatch finishStdin = new CountDownLatch(1);
    ExecWatch watch = mock(ExecWatch.class);
    when(watch.exitCode()).thenReturn(new CompletableFuture<>());
    org.mockito.Mockito.doAnswer(
            invocation -> {
              stdinRequested.countDown();
              try {
                finishStdin.await(TestClusterSupport.timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return null;
            })
        .when(watch)
        .getInput();
    ExecService service =
        new ExecService(connections, hub, authorizer) {
          @Override
          ExecWatch openExec(
              KubernetesClient client,
              String namespace,
              String pod,
              String container,
              String[] command) {
            return watch;
          }
        };
    try {
      service.retain("alice", SUB);
      assertThat(stdinRequested.await(TestClusterSupport.timeout(TIMEOUT).toMillis(), TimeUnit.MILLISECONDS))
          .as("opening thread parked in the post-open window")
          .isTrue();

      // close() runs inside the window: the watch is already published (it
      // gets closed) but the opener has not finished its bookkeeping.
      service.release("alice", SUB);
      finishStdin.countDown();

      await("open exec count settles at zero", TIMEOUT,
          () -> service.openExecCount() == 0);
      verify(watch, timeout(5000).times(1)).close();
    } finally {
      finishStdin.countDown();
      service.destroy();
    }
  }

  /**
   * Seam pin (IMPL-exec-piped-streams): fabric8 7.9.0's {@code
   * PodOperationsImpl.checkForPiped} rejects {@link java.io.PipedInputStream}
   * /{@link java.io.PipedOutputStream} sinks unconditionally — every exec died
   * at the builder with {@code Piped streams should not be used}. The builder
   * must therefore use the {@code redirecting*} path, which makes remote
   * stdout/stderr/stdin available on the returned {@link ExecWatch}
   * ({@code getOutput()}/{@code getError()}/{@code getInput()} — stdin's
   * writable stream exists only under {@code redirectingInput()}), and may
   * never route through {@code writing*}. A {@code null} container must not
   * call {@code inContainer} (it changes the request line).
   */
  @Test
  @SuppressWarnings("unchecked") // raw-type mocks of generic fabric8 DSL interfaces
  void open_exec_requests_redirected_streams_and_tty_never_writable_sinks() {
    KubernetesClient client = mock(KubernetesClient.class);
    MixedOperation<Pod, PodList, PodResource> pods = mock(MixedOperation.class);
    NonNamespaceOperation<Pod, PodList, PodResource> nsOp =
        mock(NonNamespaceOperation.class);
    PodResource pod = mock(PodResource.class);
    TtyExecOutputErrorable outErr = mock(TtyExecOutputErrorable.class);
    TtyExecErrorable err = mock(TtyExecErrorable.class);
    TtyExecErrorChannelable chan = mock(TtyExecErrorChannelable.class);
    ExecListenable tty = mock(ExecListenable.class);
    ExecWatch expected = mock(ExecWatch.class);
    when(client.pods()).thenReturn(pods);
    when(pods.inNamespace("ns")).thenReturn(nsOp);
    when(nsOp.withName("p1")).thenReturn(pod);
    when(pod.redirectingInput()).thenReturn(outErr);
    when(outErr.redirectingOutput()).thenReturn(err);
    when(err.redirectingError()).thenReturn(chan);
    when(chan.withTTY()).thenReturn(tty);
    when(tty.exec("true")).thenReturn(expected);
    ExecService service = new ExecService(connections, hub, authorizer);
    try {
      ExecWatch watch = service.openExec(client, "ns", "p1", null, new String[] {"true"});

      // Reaching the stubbed exec() proves the full redirecting chain ran.
      assertThat(watch).isSameAs(expected);
      verify(pod, never()).writingOutput(any());
      verify(pod, never()).writingError(any());
      verify(pod, never()).inContainer(anyString());
    } finally {
      service.destroy();
    }
  }

  /** Same pin, container-scoped: the redirect chain hangs off {@code inContainer}. */
  @Test
  @SuppressWarnings("unchecked") // raw-type mocks of generic fabric8 DSL interfaces
  void open_exec_with_a_container_scopes_the_redirect_chain_to_it() {
    KubernetesClient client = mock(KubernetesClient.class);
    MixedOperation<Pod, PodList, PodResource> pods = mock(MixedOperation.class);
    NonNamespaceOperation<Pod, PodList, PodResource> nsOp =
        mock(NonNamespaceOperation.class);
    PodResource pod = mock(PodResource.class);
    ContainerResource container = mock(ContainerResource.class);
    TtyExecOutputErrorable outErr = mock(TtyExecOutputErrorable.class);
    TtyExecErrorable err = mock(TtyExecErrorable.class);
    TtyExecErrorChannelable chan = mock(TtyExecErrorChannelable.class);
    ExecListenable tty = mock(ExecListenable.class);
    ExecWatch expected = mock(ExecWatch.class);
    when(client.pods()).thenReturn(pods);
    when(pods.inNamespace("ns")).thenReturn(nsOp);
    when(nsOp.withName("p1")).thenReturn(pod);
    when(pod.inContainer("app")).thenReturn(container);
    when(container.redirectingInput()).thenReturn(outErr);
    when(outErr.redirectingOutput()).thenReturn(err);
    when(err.redirectingError()).thenReturn(chan);
    when(chan.withTTY()).thenReturn(tty);
    when(tty.exec("sh", "-i")).thenReturn(expected);
    ExecService service = new ExecService(connections, hub, authorizer);
    try {
      ExecWatch watch =
          service.openExec(client, "ns", "p1", "app", new String[] {"sh", "-i"});

      assertThat(watch).isSameAs(expected);
      verify(container, never()).writingOutput(any());
      verify(container, never()).writingError(any());
    } finally {
      service.destroy();
    }
  }

  @Test
  void exec_with_a_malformed_command_reports_invalid_request() {
    // params.command is neither a List nor a String — parse rejects it
    // before any cluster resolution, so no connections stubbing is needed.
    Subscription bad =
        new Subscription(
            WsFrames.CHANNEL_EXEC, "ctx", "ns", "p1", Map.of("pod", "p1", "command", 42));
    ExecService service = new ExecService(connections, hub, authorizer);
    try {
      service.retain("alice", bad);
      verify(hub, timeout(5000))
          .sendToSubscribers(
              eq(WsFrames.CHANNEL_EXEC),
              org.mockito.ArgumentMatchers.argThat(
                  frame ->
                      WsFrames.TYPE_EXEC.equals(frame.type())
                          && frame.payload() instanceof io.github.fifty280.cluster.pilot.exec.dto.ExecFrame f
                          && "invalid-request".equals(f.notice())),
              eq("alice"));
    } finally {
      service.destroy();
    }
  }

  @Test
  void pipe_allocation_failure_reports_exec_failed() {
    ExecService service =
        new ExecService(connections, hub, authorizer) {
          @Override
          ExecSession newSession(ExecKey key) throws IOException {
            throw new IOException("no pipes");
          }
        };
    try {
      // The subscription is already acked — a session that can never start
      // must still surface an exec-failed notice, not vanish silently.
      service.retain("alice", SUB);
      verify(hub, timeout(5000))
          .sendToSubscribers(
              eq(WsFrames.CHANNEL_EXEC),
              org.mockito.ArgumentMatchers.argThat(
                  frame ->
                      WsFrames.TYPE_EXEC.equals(frame.type())
                          && "p1".equals(frame.kind())
                          && frame.payload() instanceof io.github.fifty280.cluster.pilot.exec.dto.ExecFrame f
                          && "exec-failed".equals(f.notice())),
              eq("alice"));
    } finally {
      service.destroy();
    }
  }

  @Test
  void exec_with_no_cluster_session_reports_exec_failed() {
    when(connections.session(anyString(), eq("ctx"))).thenReturn(Optional.empty());
    ExecService service = new ExecService(connections, hub, authorizer);
    try {
      service.retain("alice", SUB);
      // A session registers, the start fails, and an exec-failed notice is
      // emitted owner-scoped on the exec channel.
      verify(hub, timeout(5000))
          .sendToSubscribers(
              eq(WsFrames.CHANNEL_EXEC),
              org.mockito.ArgumentMatchers.argThat(
                  frame ->
                      WsFrames.TYPE_EXEC.equals(frame.type())
                          && "p1".equals(frame.kind())
                          && frame.payload()
                              instanceof io.github.fifty280.cluster.pilot.exec.dto.ExecFrame f
                          && "exec-failed".equals(f.notice())),
              eq("alice"));
    } finally {
      service.destroy();
    }
  }
}
