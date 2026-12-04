package io.github.fifty280.cluster.pilot.config;

import io.github.fifty280.cluster.pilot.json.KubeJson;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * Exposes {@link KubeJson#MAPPER} for injection. The Spring-Boot-managed
 * {@code com.fasterxml.jackson.databind.ObjectMapper} bean stays Jackson 2
 * for the HTTP boundary — this bean is the Jackson 3 mapper required for
 * fabric8 8.x model objects, whose custom serializers
 * ({@code Quantity}, {@code IntOrString}, …) are jackson-3-only.
 */
@Configuration
public class JsonConfig {

  @Bean
  ObjectMapper kubernetesObjectMapper() {
    return KubeJson.MAPPER;
  }
}
