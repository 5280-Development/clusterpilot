package io.github.fifty280.cluster.pilot.config;

import io.github.fifty280.cluster.pilot.cluster.ConnectionOwnerResolver;
import io.github.fifty280.cluster.pilot.cluster.ContextInfo;
import io.github.fifty280.cluster.pilot.cluster.CredentialSource;
import io.github.fifty280.cluster.pilot.cluster.FileSystemCredentialSource;
import io.github.fifty280.cluster.pilot.watch.AllowAllSubscriptionAuthorizer;
import io.github.fifty280.cluster.pilot.watch.SubscriptionAuthorizer;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * No-op defaults for extension points not yet backed by a real implementation.
 * Real beans (filesystem kubeconfig, hosted vault) replace these automatically
 * via {@link ConditionalOnMissingBean}.
 */
@Configuration
public class DefaultBeans {

  /**
   * REQ-002.1/REQ-002.5 — local mode reads {@code $KUBECONFIG}/{@code ~/.kube/config}
   * ({@code clusterpilot.kubeconfig-path}). Declared before the empty fallback so the
   * fallback backs off; a hosted composite credential source (later task) is
   * bound to a different profile and replaces this.
   *
   * <p>REQ-305.2 — the saved-kubeconfig dir ({@code clusterpilot.kubeconfigs-path},
   * the layout {@code FileSavedKubeconfigStore} writes) merges into the listing
   * after the ambient files.
   */
  @Bean
  @Profile("local")
  CredentialSource fileSystemCredentialSource(
      @Value("${clusterpilot.kubeconfig-path}") String kubeconfigPath,
      @Value("${clusterpilot.kubeconfigs-path:${user.home}/.clusterpilot/kubeconfigs}")
          Path kubeconfigsPath) {
    return FileSystemCredentialSource.fromPathSpec(kubeconfigPath, kubeconfigsPath);
  }

  /**
   * REQ-014.6 — single-tenant default: every connection belongs to the one
   * synthetic {@link ConnectionOwnerResolver#LOCAL} owner. Hosted mode
   * supplies a resolver backed by the authenticated principal — this bean
   * then backs off.
   */
  @Bean
  @ConditionalOnMissingBean
  ConnectionOwnerResolver localConnectionOwnerResolver() {
    return () -> ConnectionOwnerResolver.LOCAL;
  }

  /**
   * REQ-003.1 — local-mode default authorizer: permits every WS subscription
   * and frame. Hosted mode supplies the scoped implementation
   * (IMPL-hosted-authorization) — this bean then backs off.
   */
  @Bean
  @ConditionalOnMissingBean
  SubscriptionAuthorizer allowAllSubscriptionAuthorizer() {
    return new AllowAllSubscriptionAuthorizer();
  }

  /**
   * REQ-011.2 — wall clock for unlock-grant expiry. A bean (rather than a
   * hardwired {@code Clock.systemUTC()}) so tests can advance time
   * deterministically.
   */
  @Bean
  @ConditionalOnMissingBean
  Clock utcClock() {
    return Clock.systemUTC();
  }

  /** Empty credential source: no clusters configured yet -> {@code 200 []}. */
  @Bean
  @ConditionalOnMissingBean
  CredentialSource emptyCredentialSource() {
    return new CredentialSource() {
      @Override
      public List<ContextInfo> contexts() {
        return List.of();
      }

      @Override
      public Optional<byte[]> kubeconfig(String contextName) {
        return Optional.empty();
      }
    };
  }
}
