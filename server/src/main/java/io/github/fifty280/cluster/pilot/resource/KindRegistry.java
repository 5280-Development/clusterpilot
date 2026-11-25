package io.github.fifty280.cluster.pilot.resource;

import io.github.fifty280.cluster.pilot.cluster.ClusterSession;
import io.github.fifty280.cluster.pilot.crd.PrinterColumns;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.CellType;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.CellValue;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.ColumnDef;
import io.github.fifty280.cluster.pilot.resource.dto.TableModel.Row;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Endpoints;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.KubernetesResourceList;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.Namespaced;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.PersistentVolume;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceAccount;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionVersion;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.autoscaling.v2.HorizontalPodAutoscaler;
import io.fabric8.kubernetes.api.model.batch.v1.CronJob;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequest;
import io.fabric8.kubernetes.api.model.certificates.v1.CertificateSigningRequestCondition;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.rbac.ClusterRole;
import io.fabric8.kubernetes.api.model.rbac.ClusterRoleBinding;
import io.fabric8.kubernetes.api.model.rbac.Role;
import io.fabric8.kubernetes.api.model.rbac.RoleBinding;
import io.fabric8.kubernetes.api.model.rbac.RoleRef;
import io.fabric8.kubernetes.api.model.storage.StorageClass;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * REQ-004.1 — declarative registry of the supported core kinds (SRS Appendix
 * 4.1). Registering a kind is config: its model class plus the kind-specific
 * column extractors; the Kind/Name/Namespace/Age columns are supplied by the
 * registry itself.
 *
 * <p>The registry is also the kind-string → {@code Class} resolution used by
 * {@code ClusterSession} to start informers ({@code informer(Class)}) and by
 * the delta bridge to normalize {@code resource-delta} payloads into the same
 * {@link Row} shape the REST table returns.
 *
 * <p><b>Dynamic kinds (REQ-104.1).</b> {@code CrdDiscoveryService} registers
 * one {@link KindDef} per discovered CRD via {@link #registerDynamic}. Dynamic
 * defs are keyed by {@code <plural>.<group>} (e.g. {@code "widgets.example.com"})
 * — a bare plural alone cannot disambiguate same-named CRDs across groups —
 * while {@link #resolve} still accepts the bare plural, singular and kind name
 * as aliases. Dynamic registrations are concurrency-safe: discovery fires on
 * informer threads.
 */
@Component
public class KindRegistry {

  /**
   * One registered kind.
   *
   * @param kind lowercase plural resource name — the wire/delta key
   *     (e.g. {@code "pods"}, or {@code "widgets.example.com"} for a CRD)
   * @param kindName the API kind (e.g. {@code "Pod"})
   * @param type model class used to start the informer — the concrete model
   *     class for static kinds, {@link GenericKubernetesResource} for dynamic
   *     ones
   * @param namespaced whether the resource is namespace-scoped
   * @param columns ordered column definitions (common + kind-specific)
   * @param rdc the CRD's group/version/plural for dynamic kinds — informers
   *     for these are started via {@code ClusterSession.informer(rdc)}, not
   *     the {@code Class} overload; {@code null} marks a static kind
   */
  public record KindDef(
      String kind,
      String kindName,
      Class<? extends HasMetadata> type,
      boolean namespaced,
      List<ColumnDef> columns,
      List<Function<HasMetadata, CellValue>> extractors,
      ResourceDefinitionContext rdc) {

    /** Normalized row for one informer-cache object. */
    public Row toRow(String context, HasMetadata resource) {
      Map<String, CellValue> cells = new LinkedHashMap<>();
      for (int i = 0; i < columns.size(); i++) {
        cells.put(columns.get(i).key(), extractors.get(i).apply(resource));
      }
      var meta = resource.getMetadata();
      List<String> owners =
          meta != null && meta.getOwnerReferences() != null
              ? meta.getOwnerReferences().stream().map(OwnerReference::getUid).toList()
              : List.of();
      Map<String, String> labels =
          meta != null && meta.getLabels() != null
              ? Collections.unmodifiableMap(new LinkedHashMap<>(meta.getLabels()))
              : Map.of();
      return new Row(
          context,
          meta != null ? meta.getNamespace() : null,
          meta != null ? meta.getName() : null,
          meta != null ? meta.getUid() : null,
          Collections.unmodifiableMap(cells),
          labels,
          owners);
    }

    /**
     * REQ-104.3 — the informer serving this kind, demand-started on the
     * session. The shared routing point for every read/watch path: static
     * kinds resolve by model {@link #type}, dynamic kinds by their {@link
     * #rdc} — a bare {@code GenericKubernetesResource} Class key cannot tell
     * CRDs apart, so {@code session.informer(type)} on a dynamic def would
     * hit (or fail to start) an informer unrelated to the CRD's real
     * group/version/plural watch.
     */
    public SharedIndexInformer<? extends HasMetadata> informer(ClusterSession session) {
      return rdc != null ? session.informer(rdc) : session.informer(type);
    }

    /** The informer-store contents for this kind — same routing as {@link #informer}. */
    public List<? extends HasMetadata> list(ClusterSession session) {
      return rdc != null ? session.list(rdc) : session.list(type);
    }

    /**
     * REQ-104.3 — a live resource operation bound to this kind for the
     * read/write paths that bypass the informer cache (YAML GET/patch,
     * quick actions): {@code client.resources(Class)} for static kinds, the
     * CRD's group/version/plural {@code genericKubernetesResources(rdc)} for
     * dynamic ones — {@code resources(GenericKubernetesResource.class)} has
     * no group/version/plural to bind and would address a meaningless path.
     */
    public MixedOperation<
            ? extends HasMetadata,
            ? extends KubernetesResourceList<? extends HasMetadata>,
            ? extends Resource<? extends HasMetadata>>
        operation(KubernetesClient client) {
      if (rdc != null) {
        return client.genericKubernetesResources(rdc);
      }
      @SuppressWarnings("unchecked")
      Class<HasMetadata> modelType = (Class<HasMetadata>) type;
      return client.resources(modelType);
    }
  }

  /** Declarative column mapping: definition + typed extractor. */
  private record Column<T extends HasMetadata>(
      ColumnDef def, Function<T, CellValue> cell) {}

  private static <T extends HasMetadata> Column<T> col(
      String key, String label, CellType type, Function<T, CellValue> cell) {
    return new Column<>(new ColumnDef(key, label, type, false), cell);
  }

  /**
   * Plural (or {@code <plural>.<group>} for dynamic kinds) → def. Concurrent
   * because discovery registers/deregisters on informer threads;
   * {@link #registrationOrder} preserves insertion order for {@link #kinds}.
   */
  private final Map<String, KindDef> byPlural = new ConcurrentHashMap<>();

  /** singular/kind-name/bare-plural aliases → the canonical byPlural key. */
  private final Map<String, String> aliases = new ConcurrentHashMap<>();

  /**
   * Dynamic key → the alias spellings it claimed at registration (bare plural,
   * singular, kind name). Remembered so {@link #deregister} can re-point
   * freed aliases to a surviving same-spelling def.
   */
  private final Map<String, List<String>> claimedSpellings = new ConcurrentHashMap<>();

  private final CopyOnWriteArrayList<String> registrationOrder = new CopyOnWriteArrayList<>();

  public KindRegistry() {
    registerKinds();
  }

  /** All registered kinds, in registration order. */
  public Collection<KindDef> kinds() {
    return registrationOrder.stream()
        .map(byPlural::get)
        .filter(Objects::nonNull)
        .toList();
  }

  /**
   * Resolves a kind name — accepts the lowercase plural ({@code "pods"}),
   * the singular ({@code "pod"}) or the API kind name ({@code "Pod"}),
   * case-insensitively.
   */
  public Optional<KindDef> resolve(String kind) {
    if (kind == null) {
      return Optional.empty();
    }
    String key = kind.toLowerCase();
    KindDef def = byPlural.get(key);
    if (def == null && aliases.containsKey(key)) {
      def = byPlural.get(aliases.get(key));
    }
    return Optional.ofNullable(def);
  }

  /**
   * The normalized {@link Row} for a resource of a registered kind — the same
   * representation {@code ResourcesController} returns inside a
   * {@code TableModel}. Empty when {@code kind} is not registered.
   */
  public Optional<Row> row(String context, String kind, HasMetadata resource) {
    return resolve(kind).map(def -> def.toRow(context, resource));
  }

  // ---- registration ---------------------------------------------------------

  private <T extends HasMetadata> void register(Class<T> type, List<Column<T>> kindColumns) {
    String plural = HasMetadata.getPlural(type).toLowerCase();
    String kindName = HasMetadata.getKind(type);
    boolean namespaced = Namespaced.class.isAssignableFrom(type);

    List<ColumnDef> columns = new ArrayList<>();
    List<Function<HasMetadata, CellValue>> extractors = new ArrayList<>();

    addFramingColumns(kindName, namespaced, columns, extractors);
    for (Column<T> column : kindColumns) {
      columns.add(column.def());
      extractors.add(r -> column.cell().apply(type.cast(r)));
    }
    addAgeColumn(columns, extractors);

    KindDef def =
        new KindDef(
            plural,
            kindName,
            type,
            namespaced,
            List.copyOf(columns),
            List.copyOf(extractors),
            null);
    byPlural.put(plural, def);
    registrationOrder.addIfAbsent(plural);
    aliases.put(kindName.toLowerCase(), plural);
    String singular = HasMetadata.getSingular(type);
    if (singular != null) {
      aliases.put(singular.toLowerCase(), plural);
    }
  }

  /** Kind/Name/(Namespace) columns every kind shares, static or dynamic. */
  private static void addFramingColumns(
      String kindName,
      boolean namespaced,
      List<ColumnDef> columns,
      List<Function<HasMetadata, CellValue>> extractors) {
    columns.add(new ColumnDef("kind", "Kind", CellType.TEXT, true));
    extractors.add(r -> CellValue.text(kindName));
    columns.add(new ColumnDef("name", "Name", CellType.TEXT, true));
    extractors.add(r -> CellValue.text(r.getMetadata() != null ? r.getMetadata().getName() : null));
    if (namespaced) {
      columns.add(new ColumnDef("namespace", "Namespace", CellType.TEXT, false));
      extractors.add(
          r -> CellValue.text(r.getMetadata() != null ? r.getMetadata().getNamespace() : null));
    }
  }

  private static void addAgeColumn(
      List<ColumnDef> columns, List<Function<HasMetadata, CellValue>> extractors) {
    columns.add(new ColumnDef("age", "Age", CellType.AGE, false));
    extractors.add(
        r ->
            CellValue.age(
                r.getMetadata() != null ? r.getMetadata().getCreationTimestamp() : null));
  }

  // ---- dynamic kinds (CRDs) ---------------------------------------------------

  /**
   * The canonical registry key for a CRD: {@code <plural>.<group>} (e.g.
   * {@code "widgets.example.com"}). Two groups may legitimately ship the same
   * plural, so the plural alone can't be the key; {@link #resolve} still
   * accepts the bare plural as an alias (first registration wins on
   * collisions). {@code null} when the spec is too incomplete to key.
   */
  public static String dynamicKey(CustomResourceDefinition crd) {
    var spec = crd.getSpec();
    if (spec == null
        || spec.getNames() == null
        || spec.getNames().getPlural() == null
        || spec.getGroup() == null) {
      return null;
    }
    return spec.getNames().getPlural().toLowerCase() + "." + spec.getGroup();
  }

  /**
   * The group/version/plural a dynamic informer runs against — the CRD's
   * storage version, else its first served version. {@code null} when the CRD
   * declares no versions.
   */
  public static ResourceDefinitionContext rdcFor(CustomResourceDefinition crd) {
    CustomResourceDefinitionVersion version = storageVersion(crd);
    if (version == null) {
      return null;
    }
    var spec = crd.getSpec();
    return new ResourceDefinitionContext.Builder()
        .withGroup(spec.getGroup())
        .withVersion(version.getName())
        .withPlural(spec.getNames().getPlural())
        .withKind(spec.getNames() != null ? spec.getNames().getKind() : null)
        .withNamespaced("Namespaced".equals(spec.getScope()))
        .build();
  }

  private static CustomResourceDefinitionVersion storageVersion(
      CustomResourceDefinition crd) {
    var versions = crd.getSpec() != null ? crd.getSpec().getVersions() : null;
    if (versions == null || versions.isEmpty()) {
      return null;
    }
    return versions.stream()
        .filter(v -> Boolean.TRUE.equals(v.getStorage()))
        .findFirst()
        .orElse(
            versions.stream()
                .filter(v -> Boolean.TRUE.equals(v.getServed()))
                .findFirst()
                .orElse(versions.get(0)));
  }

  /**
   * REQ-104.1 — registers one {@link KindDef} for a discovered CRD. Columns
   * are the registry framing (kind/name[/namespace]/age) plus the storage
   * version's {@code additionalPrinterColumns}; a CRD with none gets the
   * framing alone. Re-registering (CRD update, informer resync) replaces the
   * def in place.
   *
   * @return the registered def, or empty when the CRD spec is incomplete
   */
  public Optional<KindDef> registerDynamic(CustomResourceDefinition crd) {
    String key = dynamicKey(crd);
    CustomResourceDefinitionVersion version = key == null ? null : storageVersion(crd);
    if (key == null || version == null) {
      return Optional.empty();
    }
    ResourceDefinitionContext rdc = rdcFor(crd);
    String kindName = crd.getSpec().getNames().getKind();
    boolean namespaced = rdc.isNamespaceScoped();

    List<ColumnDef> columns = new ArrayList<>();
    List<Function<HasMetadata, CellValue>> extractors = new ArrayList<>();
    addFramingColumns(kindName, namespaced, columns, extractors);
    for (PrinterColumns.PrinterColumn column :
        PrinterColumns.columns(version.getAdditionalPrinterColumns())) {
      columns.add(column.def());
      extractors.add(r -> column.extractor().apply((GenericKubernetesResource) r));
    }
    addAgeColumn(columns, extractors);

    KindDef def =
        new KindDef(
            key,
            kindName,
            GenericKubernetesResource.class,
            namespaced,
            List.copyOf(columns),
            List.copyOf(extractors),
            rdc);
    byPlural.put(key, def);
    registrationOrder.addIfAbsent(key);
    // Resolution aliases — a bare plural resolves a dynamic kind the same way
    // a static plural does; putIfAbsent keeps static registrations (and the
    // first group to claim a plural) winning on collisions.
    List<String> spellings = new ArrayList<>(3);
    spellings.add(crd.getSpec().getNames().getPlural().toLowerCase());
    String singular = crd.getSpec().getNames().getSingular();
    if (singular != null) {
      spellings.add(singular.toLowerCase());
    }
    if (kindName != null) {
      spellings.add(kindName.toLowerCase());
    }
    claimedSpellings.put(key, List.copyOf(spellings));
    spellings.forEach(spelling -> aliases.putIfAbsent(spelling, key));
    return Optional.of(def);
  }

  /**
   * Removes a dynamic kind — a CRD deletion on informer threads. Accepts any
   * spelling {@link #resolve} accepts. Static kinds are permanent; attempting
   * to deregister one is a no-op.
   *
   * @return whether a dynamic def was removed
   */
  public boolean deregister(String kind) {
    Optional<KindDef> resolved = resolve(kind);
    if (resolved.isEmpty() || resolved.get().rdc() == null) {
      return false;
    }
    KindDef def = resolved.get();
    if (!byPlural.remove(def.kind(), def)) {
      return false; // already replaced/removed by a racing registration
    }
    registrationOrder.remove(def.kind());
    aliases.values().removeIf(def.kind()::equals);
    claimedSpellings.remove(def.kind());
    repointOrphanedAliases();
    return true;
  }

  /**
   * Re-points aliases freed by a deregister to surviving dynamic defs claiming
   * the same spellings — e.g. {@code widgets.other.com} takes over bare
   * {@code "widgets"} once {@code widgets.example.com} is gone, instead of
   * leaving the spelling unresolvable. {@code registrationOrder} gives the
   * same first-claims-first collision semantics as {@link #registerDynamic}.
   */
  private void repointOrphanedAliases() {
    for (String key : registrationOrder) {
      List<String> spellings = claimedSpellings.get(key);
      if (spellings == null || !byPlural.containsKey(key)) {
        continue;
      }
      for (String spelling : spellings) {
        aliases.putIfAbsent(spelling, key);
      }
    }
  }

  /** SRS Appendix 4.1 core kinds: workloads, network, config/storage, cluster. */
  private void registerKinds() {
    // ---- workloads -----------------------------------------------------------
    register(
        Pod.class,
        List.of(
            col("ready", "Ready", CellType.NUMBER, KindRegistry::podReady),
            col(
                "status",
                "Status",
                CellType.STATUS,
                p -> CellValue.status(p.getStatus() != null ? p.getStatus().getPhase() : null)),
            col("restarts", "Restarts", CellType.NUMBER, p -> CellValue.number(podRestarts(p))),
            col("node", "Node", CellType.TEXT, p -> CellValue.text(get(() -> p.getSpec().getNodeName()))),
            col("ip", "IP", CellType.TEXT, p -> CellValue.text(get(() -> p.getStatus().getPodIP())))));

    register(
        Deployment.class,
        List.of(
            col(
                "ready",
                "Ready",
                CellType.NUMBER,
                d -> ratio(get(() -> d.getStatus().getReadyReplicas()),
                    get(() -> d.getSpec().getReplicas()))),
            col("upToDate", "Up-to-date", CellType.NUMBER,
                d -> num(get(() -> d.getStatus().getUpdatedReplicas()))),
            col("available", "Available", CellType.NUMBER,
                d -> num(get(() -> d.getStatus().getAvailableReplicas())))));

    register(
        ReplicaSet.class,
        List.of(
            col("desired", "Desired", CellType.NUMBER,
                r -> num(get(() -> r.getSpec().getReplicas()))),
            col("current", "Current", CellType.NUMBER,
                r -> num(get(() -> r.getStatus().getReplicas()))),
            col("ready", "Ready", CellType.NUMBER,
                r -> num(get(() -> r.getStatus().getReadyReplicas())))));

    register(
        StatefulSet.class,
        List.of(
            col(
                "ready",
                "Ready",
                CellType.NUMBER,
                s -> ratio(get(() -> s.getStatus().getReadyReplicas()),
                    get(() -> s.getSpec().getReplicas())))));

    register(
        DaemonSet.class,
        List.of(
            col("desired", "Desired", CellType.NUMBER,
                d -> num(get(() -> d.getStatus().getDesiredNumberScheduled()))),
            col("current", "Current", CellType.NUMBER,
                d -> num(get(() -> d.getStatus().getCurrentNumberScheduled()))),
            col("ready", "Ready", CellType.NUMBER,
                d -> num(get(() -> d.getStatus().getNumberReady()))),
            col("upToDate", "Up-to-date", CellType.NUMBER,
                d -> num(get(() -> d.getStatus().getUpdatedNumberScheduled()))),
            col("available", "Available", CellType.NUMBER,
                d -> num(get(() -> d.getStatus().getNumberAvailable())))));

    register(
        Job.class,
        List.of(
            col(
                "completions",
                "Completions",
                CellType.NUMBER,
                j -> ratio(get(() -> j.getStatus().getSucceeded()),
                    get(() -> j.getSpec().getCompletions()))),
            col("status", "Status", CellType.STATUS, j -> CellValue.status(jobStatus(j)))));

    register(
        CronJob.class,
        List.of(
            col("schedule", "Schedule", CellType.TEXT,
                c -> CellValue.text(get(() -> c.getSpec().getSchedule()))),
            col("suspend", "Suspend", CellType.TEXT,
                c -> CellValue.text(bool(get(() -> c.getSpec().getSuspend())))),
            col("active", "Active", CellType.NUMBER,
                c -> num(get(() -> c.getStatus().getActive().size()))),
            col("lastSchedule", "Last Schedule", CellType.AGE,
                c -> CellValue.age(get(() -> c.getStatus().getLastScheduleTime())))));

    // ---- network ---------------------------------------------------------------
    register(
        Service.class,
        List.of(
            col("type", "Type", CellType.TEXT,
                s -> CellValue.text(get(() -> s.getSpec().getType()))),
            col("clusterIp", "Cluster IP", CellType.TEXT,
                s -> CellValue.text(get(() -> s.getSpec().getClusterIP()))),
            col("externalIp", "External IP", CellType.TEXT, KindRegistry::serviceExternalIp),
            col("ports", "Ports", CellType.TEXT, KindRegistry::servicePorts)));

    register(
        Endpoints.class,
        List.of(
            col("endpoints", "Endpoints", CellType.TEXT, KindRegistry::endpointAddresses)));

    register(
        Ingress.class,
        List.of(
            col("class", "Class", CellType.TEXT,
                i -> CellValue.text(get(() -> i.getSpec().getIngressClassName()))),
            col("hosts", "Hosts", CellType.TEXT, KindRegistry::ingressHosts),
            col("address", "Address", CellType.TEXT, KindRegistry::ingressAddress),
            col("ports", "Ports", CellType.TEXT, KindRegistry::ingressPorts)));

    register(
        NetworkPolicy.class,
        List.of(
            col("podSelector", "Pod Selector", CellType.TEXT,
                p -> CellValue.text(
                    labels(get(() -> p.getSpec().getPodSelector().getMatchLabels()))))));

    // ---- config / storage ---------------------------------------------------------
    register(
        ConfigMap.class,
        List.of(
            col("data", "Data", CellType.NUMBER,
                c -> num(get(() -> c.getData().size())))));

    register(
        Secret.class,
        List.of(
            col("type", "Type", CellType.TEXT, s -> CellValue.text(s.getType())),
            col("data", "Data", CellType.NUMBER,
                s -> num(get(() -> s.getData().size())))));

    register(
        PersistentVolumeClaim.class,
        List.of(
            col("status", "Status", CellType.STATUS,
                p -> CellValue.status(get(() -> p.getStatus().getPhase()))),
            col("volume", "Volume", CellType.TEXT,
                p -> CellValue.text(get(() -> p.getSpec().getVolumeName()))),
            col("capacity", "Capacity", CellType.TEXT, KindRegistry::pvcCapacity),
            col("accessModes", "Access Modes", CellType.TEXT,
                p -> CellValue.text(accessModes(get(() -> p.getSpec().getAccessModes())))),
            col("storageClass", "Storage Class", CellType.TEXT,
                p -> CellValue.text(get(() -> p.getSpec().getStorageClassName())))));

    register(
        PersistentVolume.class,
        List.of(
            col("capacity", "Capacity", CellType.TEXT,
                p -> CellValue.text(quantity(get(() -> p.getSpec().getCapacity().get("storage"))))),
            col("accessModes", "Access Modes", CellType.TEXT,
                p -> CellValue.text(accessModes(get(() -> p.getSpec().getAccessModes())))),
            col("reclaimPolicy", "Reclaim Policy", CellType.TEXT,
                p -> CellValue.text(get(() -> p.getSpec().getPersistentVolumeReclaimPolicy()))),
            col("status", "Status", CellType.STATUS,
                p -> CellValue.status(get(() -> p.getStatus().getPhase()))),
            col("claim", "Claim", CellType.TEXT, KindRegistry::pvClaim),
            col("storageClass", "Storage Class", CellType.TEXT,
                p -> CellValue.text(get(() -> p.getSpec().getStorageClassName())))));

    register(
        StorageClass.class,
        List.of(
            col("provisioner", "Provisioner", CellType.TEXT,
                s -> CellValue.text(s.getProvisioner())),
            col("reclaimPolicy", "Reclaim Policy", CellType.TEXT,
                s -> CellValue.text(s.getReclaimPolicy())),
            col("volumeBindingMode", "Volume Binding Mode", CellType.TEXT,
                s -> CellValue.text(s.getVolumeBindingMode())),
            col("allowVolumeExpansion", "Allow Volume Expansion", CellType.TEXT,
                s -> CellValue.text(bool(s.getAllowVolumeExpansion())))));

    // ---- cluster / access ------------------------------------------------------------
    register(
        Namespace.class,
        List.of(
            col("status", "Status", CellType.STATUS,
                n -> CellValue.status(get(() -> n.getStatus().getPhase())))));

    register(
        Node.class,
        List.of(
            col("status", "Status", CellType.STATUS, n -> CellValue.status(nodeStatus(n))),
            col("roles", "Roles", CellType.TEXT, n -> CellValue.text(nodeRoles(n))),
            col("version", "Version", CellType.TEXT,
                n -> CellValue.text(get(() -> n.getStatus().getNodeInfo().getKubeletVersion()))),
            col("internalIp", "Internal IP", CellType.TEXT, KindRegistry::nodeInternalIp)));

    register(
        Event.class,
        List.of(
            col("type", "Type", CellType.STATUS, e -> CellValue.status(e.getType())),
            col("reason", "Reason", CellType.TEXT, e -> CellValue.text(e.getReason())),
            col("object", "Object", CellType.TEXT, KindRegistry::eventObject),
            col("message", "Message", CellType.TEXT, e -> CellValue.text(e.getMessage())),
            col("lastSeen", "Last Seen", CellType.AGE,
                e -> CellValue.age(e.getLastTimestamp()))));

    register(
        ServiceAccount.class,
        List.of(
            col("secrets", "Secrets", CellType.NUMBER,
                s -> num(get(() -> s.getSecrets().size())))));

    register(
        HorizontalPodAutoscaler.class,
        List.of(
            col("reference", "Reference", CellType.TEXT, KindRegistry::hpaReference),
            col("targets", "Targets", CellType.TEXT, KindRegistry::hpaTargets),
            col("minPods", "Min Pods", CellType.NUMBER,
                h -> num(get(() -> h.getSpec().getMinReplicas()))),
            col("maxPods", "Max Pods", CellType.NUMBER,
                h -> num(get(() -> h.getSpec().getMaxReplicas()))),
            col("replicas", "Replicas", CellType.NUMBER,
                h -> num(get(() -> h.getStatus().getCurrentReplicas())))));

    // ---- rbac --------------------------------------------------------------------
    register(
        Role.class,
        List.of(
            col("rules", "Rules", CellType.NUMBER,
                r -> num(get(() -> r.getRules().size())))));

    register(
        RoleBinding.class,
        List.of(
            col("roleRef", "Role", CellType.TEXT, KindRegistry::roleRef),
            col("subjects", "Subjects", CellType.NUMBER,
                b -> num(get(() -> b.getSubjects().size())))));

    register(
        ClusterRole.class,
        List.of(
            col("rules", "Rules", CellType.NUMBER,
                c -> num(get(() -> c.getRules().size())))));

    register(
        ClusterRoleBinding.class,
        List.of(
            col("roleRef", "Role", CellType.TEXT, KindRegistry::roleRef),
            col("subjects", "Subjects", CellType.NUMBER,
                b -> num(get(() -> b.getSubjects().size())))));

    // ---- certificates ----------------------------------------------------------
    register(
        CertificateSigningRequest.class,
        List.of(
            col("signer", "Signer", CellType.TEXT,
                c -> CellValue.text(get(() -> c.getSpec().getSignerName()))),
            col("requestor", "Requestor", CellType.TEXT,
                c -> CellValue.text(get(() -> c.getSpec().getUsername()))),
            col("requestedDuration", "Requested Duration", CellType.TEXT,
                c -> CellValue.text(csrDuration(get(() -> c.getSpec().getExpirationSeconds())))),
            col("condition", "Condition", CellType.STATUS,
                c -> CellValue.status(csrCondition(c)))));
  }

  // ---- extractor helpers ---------------------------------------------------------

  /** Null-safe field access for deeply nested spec/status paths. */
  private static <T> T get(Supplier<T> path) {
    try {
      return path.get();
    } catch (NullPointerException e) {
      return null;
    }
  }

  private static CellValue num(Integer i) {
    return CellValue.number(i != null ? i : 0);
  }

  private static String bool(Boolean b) {
    return b == null ? null : b.toString();
  }

  /** Ready-style cell: display "have/want", numeric sort value is the fraction. */
  private static CellValue ratio(Integer have, Integer want) {
    long h = have != null ? have : 0;
    long w = want != null ? want : 0;
    return CellValue.number(w == 0 ? 0.0 : (double) h / w, h + "/" + w);
  }

  private static String labels(Map<String, String> labels) {
    if (labels == null || labels.isEmpty()) {
      return null;
    }
    return labels.entrySet().stream()
        .map(e -> e.getKey() + "=" + e.getValue())
        .collect(Collectors.joining(","));
  }

  private static String quantity(io.fabric8.kubernetes.api.model.Quantity q) {
    return q != null ? q.toString() : null;
  }

  private static String accessModes(List<String> modes) {
    if (modes == null) {
      return null;
    }
    Map<String, String> abbrev =
        Map.of(
            "ReadWriteOnce", "RWO",
            "ReadOnlyMany", "ROX",
            "ReadWriteMany", "RWX",
            "ReadWriteOncePod", "RWOP");
    return modes.stream().map(m -> abbrev.getOrDefault(m, m)).collect(Collectors.joining(","));
  }

  // ---- pod ---------------------------------------------------------------------

  private static CellValue podReady(Pod pod) {
    List<ContainerStatus> statuses =
        pod.getStatus() != null && pod.getStatus().getContainerStatuses() != null
            ? pod.getStatus().getContainerStatuses()
            : List.of();
    int total =
        pod.getSpec() != null && pod.getSpec().getContainers() != null
            ? pod.getSpec().getContainers().size()
            : statuses.size();
    long ready = statuses.stream().filter(s -> Boolean.TRUE.equals(s.getReady())).count();
    return CellValue.number(total == 0 ? 0.0 : (double) ready / total, ready + "/" + total);
  }

  private static long podRestarts(Pod pod) {
    if (pod.getStatus() == null || pod.getStatus().getContainerStatuses() == null) {
      return 0;
    }
    return pod.getStatus().getContainerStatuses().stream()
        .mapToLong(s -> s.getRestartCount() != null ? s.getRestartCount() : 0)
        .sum();
  }

  // ---- job ---------------------------------------------------------------------

  private static String jobStatus(Job job) {
    List<io.fabric8.kubernetes.api.model.batch.v1.JobCondition> conditions =
        get(() -> job.getStatus().getConditions());
    if (conditions != null) {
      for (var condition : conditions) {
        if ("True".equals(condition.getStatus()) && condition.getType() != null) {
          String status =
              switch (condition.getType()) {
                case "Complete" -> "Complete";
                case "Failed" -> "Failed";
                case "Suspended" -> "Suspended";
                default -> null;
              };
          if (status != null) {
            return status;
          }
        }
      }
    }
    Integer active = get(() -> job.getStatus().getActive());
    return active != null && active > 0 ? "Running" : null;
  }

  // ---- service / endpoints --------------------------------------------------------

  private static CellValue serviceExternalIp(Service service) {
    List<String> ips = get(() -> service.getSpec().getExternalIPs());
    if (ips != null && !ips.isEmpty()) {
      return CellValue.text(String.join(",", ips));
    }
    var ingress = get(() -> service.getStatus().getLoadBalancer().getIngress());
    if (ingress != null && !ingress.isEmpty()) {
      var first = ingress.get(0);
      return CellValue.text(first.getIp() != null ? first.getIp() : first.getHostname());
    }
    return CellValue.text(null);
  }

  private static CellValue servicePorts(Service service) {
    var ports = get(() -> service.getSpec().getPorts());
    if (ports == null || ports.isEmpty()) {
      return CellValue.text(null);
    }
    return CellValue.text(
        ports.stream()
            .map(p -> p.getPort() + (p.getProtocol() != null ? "/" + p.getProtocol() : ""))
            .collect(Collectors.joining(",")));
  }

  private static CellValue endpointAddresses(Endpoints endpoints) {
    var subsets = endpoints.getSubsets();
    if (subsets == null || subsets.isEmpty()) {
      return CellValue.text(null);
    }
    List<String> addresses = new ArrayList<>();
    for (var subset : subsets) {
      List<String> ips =
          subset.getAddresses() == null
              ? List.of()
              : subset.getAddresses().stream().map(a -> a.getIp()).toList();
      List<String> ports =
          subset.getPorts() == null
              ? List.of()
              : subset.getPorts().stream().map(p -> String.valueOf(p.getPort())).toList();
      for (String ip : ips) {
        if (ports.isEmpty()) {
          addresses.add(ip);
        } else {
          for (String port : ports) {
            addresses.add(ip + ":" + port);
          }
        }
      }
    }
    return CellValue.text(String.join(",", addresses));
  }

  // ---- ingress ---------------------------------------------------------------------

  private static CellValue ingressHosts(Ingress ingress) {
    var rules = get(() -> ingress.getSpec().getRules());
    if (rules == null || rules.isEmpty()) {
      return CellValue.text(null);
    }
    return CellValue.text(
        rules.stream().map(r -> r.getHost()).filter(h -> h != null).collect(Collectors.joining(",")));
  }

  private static CellValue ingressAddress(Ingress ingress) {
    var entries = get(() -> ingress.getStatus().getLoadBalancer().getIngress());
    if (entries == null || entries.isEmpty()) {
      return CellValue.text(null);
    }
    return CellValue.text(
        entries.stream()
            .map(e -> e.getIp() != null ? e.getIp() : e.getHostname())
            .filter(a -> a != null)
            .collect(Collectors.joining(",")));
  }

  private static CellValue ingressPorts(Ingress ingress) {
    boolean tls = get(() -> ingress.getSpec().getTls()) != null
        && !ingress.getSpec().getTls().isEmpty();
    return CellValue.text(tls ? "80,443" : "80");
  }

  // ---- persistent volumes -------------------------------------------------------------

  private static CellValue pvcCapacity(PersistentVolumeClaim pvc) {
    var capacity = get(() -> pvc.getStatus().getCapacity().get("storage"));
    if (capacity == null) {
      capacity = get(() -> pvc.getSpec().getResources().getRequests().get("storage"));
    }
    return CellValue.text(quantity(capacity));
  }

  private static CellValue pvClaim(PersistentVolume pv) {
    var ref = get(() -> pv.getSpec().getClaimRef());
    if (ref == null) {
      return CellValue.text(null);
    }
    return CellValue.text(ref.getNamespace() + "/" + ref.getName());
  }

  // ---- node -----------------------------------------------------------------------------

  private static String nodeStatus(Node node) {
    var conditions = get(() -> node.getStatus().getConditions());
    if (conditions != null) {
      for (var condition : conditions) {
        if ("Ready".equals(condition.getType())) {
          return "True".equals(condition.getStatus()) ? "Ready" : "NotReady";
        }
      }
    }
    return null;
  }

  private static String nodeRoles(Node node) {
    var labels = node.getMetadata() != null ? node.getMetadata().getLabels() : null;
    if (labels == null) {
      return null;
    }
    String roles =
        labels.keySet().stream()
            .filter(k -> k.startsWith("node-role.kubernetes.io/"))
            .map(k -> k.substring("node-role.kubernetes.io/".length()))
            .sorted()
            .collect(Collectors.joining(","));
    return roles.isEmpty() ? "<none>" : roles;
  }

  private static CellValue nodeInternalIp(Node node) {
    var addresses = get(() -> node.getStatus().getAddresses());
    if (addresses == null) {
      return CellValue.text(null);
    }
    return CellValue.text(
        addresses.stream()
            .filter(a -> "InternalIP".equals(a.getType()))
            .map(a -> a.getAddress())
            .findFirst()
            .orElse(null));
  }

  // ---- event ------------------------------------------------------------------------------

  private static CellValue eventObject(Event event) {
    var ref = event.getInvolvedObject();
    if (ref == null) {
      return CellValue.text(null);
    }
    return CellValue.text(ref.getKind() + "/" + ref.getName());
  }

  // ---- certificate signing requests -------------------------------------------

  /**
   * The {@code kubectl get csr} CONDITION column: the True conditions' types
   * joined (e.g. {@code "Approved,Issued"}), or {@code "Pending"} while the
   * request awaits a decision.
   */
  private static String csrCondition(CertificateSigningRequest csr) {
    List<CertificateSigningRequestCondition> conditions =
        get(() -> csr.getStatus().getConditions());
    if (conditions == null || conditions.isEmpty()) {
      return "Pending";
    }
    List<String> types =
        conditions.stream()
            .filter(c -> "True".equals(c.getStatus()))
            .map(CertificateSigningRequestCondition::getType)
            .filter(Objects::nonNull)
            .toList();
    return types.isEmpty() ? "Pending" : String.join(",", types);
  }

  /**
   * The REQUESTEDDURATION column — spec.expirationSeconds rendered as a
   * compact duration ({@code 3600 → "1h"}, {@code 600 → "10m"}).
   */
  private static String csrDuration(Integer seconds) {
    if (seconds == null) {
      return null;
    }
    if (seconds % 3600 == 0) {
      return (seconds / 3600) + "h";
    }
    if (seconds % 60 == 0) {
      return (seconds / 60) + "m";
    }
    return seconds + "s";
  }

  // ---- hpa -----------------------------------------------------------------------------------

  private static CellValue hpaReference(HorizontalPodAutoscaler hpa) {
    var ref = get(() -> hpa.getSpec().getScaleTargetRef());
    if (ref == null) {
      return CellValue.text(null);
    }
    return CellValue.text(ref.getKind() + "/" + ref.getName());
  }

  private static CellValue hpaTargets(HorizontalPodAutoscaler hpa) {
    var metrics = get(() -> hpa.getSpec().getMetrics());
    if (metrics == null || metrics.isEmpty()) {
      return CellValue.text(null);
    }
    return CellValue.text(
        metrics.stream()
            .map(
                m -> {
                  var resource = m.getResource();
                  if (resource != null
                      && resource.getTarget() != null
                      && resource.getTarget().getAverageUtilization() != null) {
                    return resource.getName()
                        + ": "
                        + resource.getTarget().getAverageUtilization()
                        + "%";
                  }
                  if (resource != null && resource.getTarget() != null
                      && resource.getTarget().getAverageValue() != null) {
                    return resource.getName() + ": " + resource.getTarget().getAverageValue();
                  }
                  return m.getType();
                })
            .collect(Collectors.joining(", ")));
  }

  // ---- rbac ----------------------------------------------------------------------------------

  /** RoleBinding's roleRef rendered as {@code kind/name} (Role or ClusterRole). */
  private static CellValue roleRef(RoleBinding binding) {
    return CellValue.text(roleRefText(binding.getRoleRef()));
  }

  /** ClusterRoleBinding's roleRef — always a ClusterRole. */
  private static CellValue roleRef(ClusterRoleBinding binding) {
    return CellValue.text(roleRefText(binding.getRoleRef()));
  }

  private static String roleRefText(RoleRef ref) {
    if (ref == null) {
      return null;
    }
    return ref.getKind() + "/" + ref.getName();
  }
}
