package io.github.fifty280.cluster.pilot.cp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager;
import io.github.fifty280.cluster.pilot.cluster.ClusterConnectionManager.UnknownConnectionException;
import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.cluster.model.ProtectionState;
import io.github.fifty280.cluster.pilot.cp.CpService.CpDownload;
import io.github.fifty280.cluster.pilot.cp.CpService.CpExecException;
import io.github.fifty280.cluster.pilot.cp.CpService.PodNotFoundException;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * REQ-902 — unit coverage for {@link CpService}: path splitting, the tar
 * header gate on upload bodies, session/pod resolution (404s), stdin/stdout
 * plumbing through the {@link CpExecOpener} seam, and the remote-exit
 * failure mapping. The fabric8 DSL is mocked — no API server is involved.
 */
class CpServiceTest {

  private final ClusterConnectionManager connections = mock(ClusterConnectionManager.class);
  private final ConnectionOwnerResolver owners = () -> ConnectionOwnerResolver.LOCAL;
  private final KubernetesClient client = mock(KubernetesClient.class);
  private final ClusterSession cluster =
      new ClusterSession("ctx", ProtectionState.OPEN, client);

  private final List<StubWatch> watches = new CopyOnWriteArrayList<>();

  /** Pre-seeded remote stream bytes — the opener copies them into each new watch. */
  private byte[] nextStdout = new byte[0];
  private byte[] nextStderr = new byte[0];

  private final CpService service =
      new CpService(connections, owners, (c, ns, pod, container, command) -> {
        StubWatch watch = new StubWatch();
        watch.namespace = ns;
        watch.pod = pod;
        watch.container = container;
        watch.command = command;
        watch.stdout = nextStdout;
        watch.stderr = nextStderr;
        watches.add(watch);
        return watch;
      });

  /** Minimal stub exec — stdout/stderr pre-seeded, stdin captured, exit completes on stdin close. */
  static final class StubWatch implements ExecWatch {
    final ByteArrayOutputStream stdin = new ByteArrayOutputStream();
    final CompletableFuture<Integer> exit = new CompletableFuture<>();
    final AtomicBoolean closed = new AtomicBoolean();
    byte[] stdout = new byte[0];
    byte[] stderr = new byte[0];
    String namespace;
    String pod;
    String container;
    String[] command;
    boolean exitOnStdinClose;
    int stdinCloseExit = 0;

    private final OutputStream input =
        new OutputStream() {
          @Override
          public void write(int b) {
            stdin.write(b);
          }

          @Override
          public void write(byte[] b, int off, int len) {
            stdin.write(b, off, len);
          }

          @Override
          public void close() {
            if (exitOnStdinClose) {
              exit.complete(stdinCloseExit);
            }
          }
        };

    void feedStdout(byte[] bytes) {
      stdout = bytes;
    }

    void feedStderr(String text) {
      stderr = text.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public OutputStream getInput() {
      return input;
    }

    @Override
    public InputStream getOutput() {
      return new ByteArrayInputStream(stdout);
    }

    @Override
    public InputStream getError() {
      return new ByteArrayInputStream(stderr);
    }

    @Override
    public InputStream getErrorChannel() {
      return InputStream.nullInputStream();
    }

    @Override
    public CompletableFuture<Integer> exitCode() {
      return exit;
    }

    @Override
    public void resize(int cols, int rows) {}

    @Override
    public void close() {
      closed.set(true);
    }
  }

  @SuppressWarnings("unchecked") // raw-type mocks of generic fabric8 DSL interfaces
  private void connectWithPod(String namespace, String name) {
    MixedOperation<Pod, PodList, PodResource> pods = mock(MixedOperation.class);
    NonNamespaceOperation<Pod, PodList, PodResource> nsOp =
        mock(NonNamespaceOperation.class);
    PodResource pod = mock(PodResource.class);
    when(client.pods()).thenReturn(pods);
    when(pods.inNamespace(anyString())).thenReturn(nsOp);
    when(nsOp.withName(anyString())).thenReturn(pod);
    when(pod.get())
        .thenAnswer(
            ignored ->
                new PodBuilder()
                    .withNewMetadata()
                    .withNamespace(namespace)
                    .withName(name)
                    .endMetadata()
                    .build());
    when(connections.session("local", "ctx")).thenReturn(Optional.of(cluster));
  }

  private StubWatch lastWatch() {
    assertThat(watches).hasSize(1);
    return watches.get(0);
  }

  // ---- path + tar validation --------------------------------------------------

  @Test
  void split_path_maps_to_tar_directory_and_base() {
    assertThat(CpService.splitPath("/var/log/app.log"))
        .containsExactly("/var/log", "app.log");
    assertThat(CpService.splitPath("/var/log/")).containsExactly("/var", "log");
    assertThat(CpService.splitPath("/file")).containsExactly("/", "file");
    assertThat(CpService.splitPath("relative/dir/")).containsExactly("relative", "dir");
    assertThat(CpService.splitPath("bare")).containsExactly(".", "bare");
    assertThat(CpService.splitPath("/")).containsExactly("/", ".");
  }

  @Test
  void tar_checksum_gate_accepts_a_real_header() {
    byte[] tar = CpTestSupport.tarOf("hello.txt", "hello".getBytes(StandardCharsets.UTF_8));
    byte[] block = new byte[CpService.TAR_BLOCK];
    System.arraycopy(tar, 0, block, 0, block.length);
    assertThat(CpService.hasValidChecksum(block)).isTrue();
  }

  @Test
  void tar_checksum_gate_rejects_garbage_and_zero_blocks() {
    byte[] garbage = "not a tar archive, just text".getBytes(StandardCharsets.UTF_8);
    byte[] block = new byte[CpService.TAR_BLOCK];
    System.arraycopy(garbage, 0, block, 0, garbage.length);
    assertThat(CpService.hasValidChecksum(block)).isFalse();
    assertThat(CpService.hasValidChecksum(new byte[CpService.TAR_BLOCK])).isFalse();
  }

  // ---- download ---------------------------------------------------------------

  @Test
  void download_streams_the_remote_archive() throws Exception {
    connectWithPod("ns", "p1");
    byte[] tar = CpTestSupport.tarOf("hello.txt", "hello".getBytes(StandardCharsets.UTF_8));
    nextStdout = tar; // remote tar's archive is live from the exec open

    CpDownload dl = service.openDownload("ctx", "ns", "p1", "/var/log/app.log", null);
    StubWatch watch = lastWatch();
    assertThat(watch.command)
        .containsExactly("tar", "cf", "-", "-C", "/var/log", "app.log");
    watch.exit.complete(0);

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    service.streamDownload(dl, out);
    assertThat(out.toByteArray()).isEqualTo(tar);
    assertThat(watch.closed.get()).as("watch closed after the transfer").isTrue();
  }

  @Test
  void download_remote_tar_failure_raises_exec_error() {
    connectWithPod("ns", "p1");
    nextStderr = "tar: /nope: Cannot stat: No such file or directory"
        .getBytes(StandardCharsets.UTF_8);
    CpDownload dl = service.openDownload("ctx", "ns", "p1", "/nope", null);
    StubWatch watch = lastWatch();
    watch.exit.complete(1);

    assertThatThrownBy(() -> service.streamDownload(dl, new ByteArrayOutputStream()))
        .isInstanceOf(CpExecException.class)
        .hasMessageContaining("Cannot stat");
    assertThat(watch.closed.get()).isTrue();
  }

  @Test
  void download_with_container_scopes_the_exec() {
    connectWithPod("ns", "p1");
    service.openDownload("ctx", "ns", "p1", "/f", "sidecar");
    assertThat(lastWatch().container).isEqualTo("sidecar");
  }

  // ---- upload -----------------------------------------------------------------

  @Test
  void upload_pipes_the_body_to_remote_stdin() throws Exception {
    connectWithPod("ns", "p1");
    byte[] tar = CpTestSupport.tarOf("hello.txt", "hello".getBytes(StandardCharsets.UTF_8));

    // The stub completes the exit when stdin closes — the remote tar's EOF.
    watches.clear();
    CpService exitOnClose =
        new CpService(
            connections,
            owners,
            (c, ns, pod, container, command) -> {
              StubWatch w = new StubWatch();
              w.exitOnStdinClose = true;
              w.command = command;
              watches.add(w);
              return w;
            });

    exitOnClose.upload("ctx", "ns", "p1", "/data", null, new ByteArrayInputStream(tar));

    StubWatch watch = lastWatch();
    assertThat(watch.command).containsExactly("tar", "xf", "-", "-C", "/data");
    assertThat(watch.stdin.toByteArray()).isEqualTo(tar);
    assertThat(watch.closed.get()).isTrue();
  }

  @Test
  void upload_rejects_a_non_tar_body() {
    connectWithPod("ns", "p1");
    byte[] junk = new byte[CpService.TAR_BLOCK];
    junk[0] = 'x';
    assertThatThrownBy(
            () -> service.upload("ctx", "ns", "p1", "/data", null, new ByteArrayInputStream(junk)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("tar");
    assertThat(watches).as("no exec opened for a rejected body").isEmpty();
  }

  @Test
  void upload_rejects_an_empty_body() {
    connectWithPod("ns", "p1");
    assertThatThrownBy(
            () ->
                service.upload(
                    "ctx", "ns", "p1", "/data", null, InputStream.nullInputStream()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void upload_remote_extract_failure_raises_exec_error() {
    connectWithPod("ns", "p1");
    byte[] tar = CpTestSupport.tarOf("f", new byte[] {1});
    watches.clear();
    CpService failing =
        new CpService(
            connections,
            owners,
            (c, ns, pod, container, command) -> {
              StubWatch w = new StubWatch();
              w.exitOnStdinClose = true;
              w.stdinCloseExit = 2;
              w.feedStderr("tar: /data: Cannot mkdir: Permission denied");
              watches.add(w);
              return w;
            });

    assertThatThrownBy(
            () ->
                failing.upload("ctx", "ns", "p1", "/data", null, new ByteArrayInputStream(tar)))
        .isInstanceOf(CpExecException.class)
        .hasMessageContaining("exit 2")
        .hasMessageContaining("Permission denied");
    assertThat(lastWatch().closed.get()).isTrue();
  }

  @Test
  void upload_exec_open_failure_raises_exec_error() {
    connectWithPod("ns", "p1");
    byte[] tar = CpTestSupport.tarOf("f", new byte[] {1});
    CpService failing =
        new CpService(
            connections,
            owners,
            (c, ns, pod, container, command) -> {
              throw new RuntimeException("websocket upgrade refused");
            });
    assertThatThrownBy(
            () ->
                failing.upload("ctx", "ns", "p1", "/data", null, new ByteArrayInputStream(tar)))
        .isInstanceOf(CpExecException.class)
        .hasMessageContaining("exec open failed");
  }

  // ---- resolution ---------------------------------------------------------------

  @Test
  void unknown_context_is_not_found() {
    when(connections.session("local", "ghost")).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.openDownload("ghost", "ns", "p1", "/f", null))
        .isInstanceOf(UnknownConnectionException.class);
    assertThatThrownBy(
            () ->
                service.upload(
                    "ghost", "ns", "p1", "/d", null, new ByteArrayInputStream(new byte[512])))
        .isInstanceOf(UnknownConnectionException.class);
  }

  @Test
  void unknown_pod_is_not_found() {
    MixedOperation<Pod, PodList, PodResource> pods = mockPods(null);
    when(client.pods()).thenReturn(pods);
    when(connections.session("local", "ctx")).thenReturn(Optional.of(cluster));
    assertThatThrownBy(() -> service.openDownload("ctx", "ns", "ghost", "/f", null))
        .isInstanceOf(PodNotFoundException.class);
  }

  @Test
  void blank_path_is_a_bad_request() {
    assertThatThrownBy(() -> service.openDownload("ctx", "ns", "p1", "  ", null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @SuppressWarnings("unchecked")
  private static MixedOperation<Pod, PodList, PodResource> mockPods(Pod result) {
    MixedOperation<Pod, PodList, PodResource> pods = mock(MixedOperation.class);
    NonNamespaceOperation<Pod, PodList, PodResource> nsOp =
        mock(NonNamespaceOperation.class);
    PodResource pod = mock(PodResource.class);
    when(pods.inNamespace(anyString())).thenReturn(nsOp);
    when(nsOp.withName(anyString())).thenReturn(pod);
    when(pod.get()).thenReturn(result);
    return pods;
  }
}
