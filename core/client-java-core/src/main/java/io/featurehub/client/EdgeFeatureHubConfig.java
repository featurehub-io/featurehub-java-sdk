package io.featurehub.client;

import io.featurehub.client.utils.SafeLog;
import io.featurehub.client.usage.UsageAdapter;
import io.featurehub.client.usage.UsageEvent;
import io.featurehub.client.usage.UsageEventWithFeature;
import io.featurehub.client.usage.UsagePlugin;
import io.featurehub.javascript.JavascriptObjectMapper;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class EdgeFeatureHubConfig implements FeatureHubConfig {
  private static final Logger log = LoggerFactory.getLogger(EdgeFeatureHubConfig.class);

  @NotNull
  private final String realtimeUrl;
  private final boolean serverEvaluation;
  // a connection has been made: one made after it replaces it (transport.replaced_connection). Guarded by edgeLock
  private boolean edgeMade;
  // the provider of connections gave none: it is not asked again until another is set. Guarded by edgeLock
  private boolean gaveNoConnection;
  // how many connections this thread is making, nested when a provider of connections asks for another. Guarded by
  // edgeLock
  private int makingDepth;
  private static final String NO_CONNECTION = "the EdgeService supplier gave no connection, and is not asked again";
  @NotNull
  private final String edgeUrl;
  @NotNull
  private final List<String> apiKeys;
  private final UUID environmentId;
  private final boolean noopMode;
  // read-only mode: features from a shared store alone (feature-store.yaml read_only)
  private final boolean readOnly;
  // the shared stores of a read-only config, which it closes
  private final List<RawUpdateFeatureListener> sharedStores = new java.util.concurrent.CopyOnWriteArrayList<>();
  // the repository made here, which close() closes. One given to setRepository belongs to whoever made it.
  private final ClientFeatureRepository ownRepository = new ClientFeatureRepository();
  @Nullable
  private InternalFeatureRepository repository = ownRepository;
  @Nullable
  private EdgeService edgeService;
  @Nullable
  private Supplier<EdgeService> edgeServiceSupplier;
  // given to setEdgeService, so choosing a mode doesn't replace it
  private boolean customEdgeService;

  @Nullable private ServerEvalFeatureContext serverEvalFeatureContext;

  @Nullable FeatureHubClientFactory edgeFactory;

  @Nullable TestApi testApi;

  @Nullable private UsageAdapter usageAdapter;

  private volatile boolean closed = false;
  // featurehub-protocol.yaml transport.one_connection: the check for an edge service and its creation are one step,
  // and none is made once closed. Guards edgeService, serverEvalFeatureContext and the change to closed.
  private final Object edgeLock = new Object();

  // the mode, once it has been chosen: in code, or (when the code chooses none) from FEATUREHUB_CONNECT_TYPE and
  // FEATUREHUB_CONNECT_INTERVAL as the first connection is made
  private EdgeType edgeType = null;
  // the poll interval given in code, if any
  @Nullable private Duration codeInterval;
  // the poll interval in use, once the mode has been chosen
  @Nullable private Duration interval;
  @Nullable private final String edgeUrlQuery;
  // your own server's features URL, when the features come from there rather than FeatureHub
  @Nullable private final String featuresUrl;
  /**
   * The environment id of a config with no API key (feature-store.yaml store.target.derived.environmentId), the
   * same placeholder the other SDKs use.
   */
  public static final UUID NO_API_KEY_ENVIRONMENT_ID = UUID.fromString("3ea0f571-c153-48bf-9543-df76c6f9ca50");
  private final Map<String, String> extraHeaders = new LinkedHashMap<>();
  /**
   * The interval restActive() and restPassive() poll at when FEATUREHUB_CONNECT_INTERVAL is not set.
   */
  public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(180);

  /**
   * Creates an {@code EdgeFeatureHubConfig} in noop mode: no remote edge server is contacted.
   * Features must be loaded directly into the repository (e.g. via {@code LocalYamlFeatureStore}).
   */
  public EdgeFeatureHubConfig() {
    this.noopMode = true;
    this.readOnly = false;
    this.apiKeys = Collections.emptyList();
    this.realtimeUrl = "";
    this.edgeUrl = "";
    this.serverEvaluation = false;
    this.environmentId = NO_API_KEY_ENVIRONMENT_ID;
    this.edgeType = EdgeType.REST_PASSIVE;
    this.interval = Duration.ZERO;
    this.edgeUrlQuery = null;
    this.featuresUrl = null;
    this.usageAdapter = new UsageAdapter(repository);
  }

  /**
   * A config that fetches its features from your own server, which re-serves FeatureHub's as snapshots
   * (feature-snapshot-protocol.yaml client), rather than from FeatureHub. It has no API key and never talks to
   * FeatureHub. It polls: actively by default ({@link #restActive()}), or passively ({@link #restPassive()});
   * streaming is not possible. The context is not sent: the server serves the features with their strategies, and
   * each context evaluates them itself.
   *
   * @param featuresUrl the full URL of your server's features endpoint; it may already have query parameters
   */
  public static EdgeFeatureHubConfig forFeaturesUrl(@NotNull String featuresUrl) {
    return new EdgeFeatureHubConfig(featuresUrl, false);
  }

  /**
   * As {@link #forFeaturesUrl(String)}, choosing whether the context is sent. With {@code sendContext} the server
   * evaluates the features for the context, sent as query parameters, and this config holds a single context, as
   * one with a server-evaluated key does.
   */
  public static EdgeFeatureHubConfig forFeaturesUrl(@NotNull String featuresUrl, boolean sendContext) {
    return new EdgeFeatureHubConfig(featuresUrl, sendContext);
  }

  private EdgeFeatureHubConfig(@NotNull String featuresUrl, boolean sendContext) {
    if (featuresUrl.trim().isEmpty()) {
      throw new FeatureHubValidationException("the features URL is empty");
    }

    refuseEscapedHostName(featuresUrl);

    this.noopMode = false;
    this.readOnly = false;
    this.apiKeys = Collections.emptyList();
    this.featuresUrl = featuresUrl;
    this.edgeUrl = "";
    this.realtimeUrl = "";
    this.edgeUrlQuery = null;
    this.serverEvaluation = sendContext;
    this.environmentId = NO_API_KEY_ENVIRONMENT_ID;
    this.usageAdapter = new UsageAdapter(repository);

    usageAdapter.registerPlugin(new UsagePlugin() {
      @Override
      public void send(UsageEvent event) {
        if (event instanceof UsageEventWithFeature) {
          passiveRefresh();
        }
      }
    });

    // featurehub-protocol.yaml passive_polling: reading a feature that isn't held asks too, through the same interval
    // check, or a failed first request would be the last (awaiting_features) and a flag made since never seen
    repository.onReadNotHeld(this::passiveRefresh);
  }

  @Override
  public @Nullable String getFeaturesUrl() {
    return featuresUrl;
  }

  /**
   * Read-only mode (feature-store.yaml read_only): the features come from a shared store alone, such as a Redis store
   * created with this config, which reads them at the start and then every refresh interval (5 seconds unless it is
   * given one) and never writes. There is no connection to FeatureHub, so another process, with a FeatureHub
   * connection and a store that is not read-only on the same Redis and prefix, must keep the store up to date.
   *
   * <p>The API key must be client evaluated: it only names the environment, and is sent nowhere. The Edge URL, the
   * mode and FEATUREHUB_EDGE_URL and FEATUREHUB_CONNECT_* are ignored. Creating no shared store before the config
   * starts ({@link #init()}, {@link #newContext()} or {@link #waitForReady}) is a validation error. If the store holds
   * no features yet, the config is not ready until it does.
   *
   * @throws FeatureHubValidationException without an API key, or with a server-evaluated one
   */
  public static EdgeFeatureHubConfig readOnly(@Nullable String apiKey) {
    return new EdgeFeatureHubConfig(apiKey);
  }

  /**
   * As {@link #readOnly(String)}, with the API key from FEATUREHUB_CLIENT_API_KEY.
   *
   * @throws FeatureHubValidationException if it is not set, or is server evaluated
   */
  public static EdgeFeatureHubConfig readOnly() {
    final String apiKey = FeatureHubEnvironment.get(FeatureHubEnvironment.CLIENT_API_KEY);

    if (apiKey == null) {
      throw new FeatureHubValidationException(String.format("read-only mode needs a client-evaluated API key: give " +
        "one in code or set %s", FeatureHubEnvironment.CLIENT_API_KEY));
    }

    return new EdgeFeatureHubConfig(apiKey);
  }

  private EdgeFeatureHubConfig(@Nullable String apiKey) {
    if (apiKey == null || apiKey.trim().isEmpty()) {
      throw new FeatureHubValidationException("read-only mode needs an API key: it names the environment in the store");
    }

    if (!FeatureHubConfig.sdkKeyIsClientSideEvaluated(Collections.singletonList(apiKey))) {
      throw new FeatureHubValidationException("read-only mode needs a client-evaluated API key: a server-evaluated " +
        "key's features were evaluated for one context and are never stored");
    }

    // the key only names the environment in the store: without one, it would read keys nobody writes
    final UUID keyEnvironment = environmentIdOf(apiKey);
    if (keyEnvironment.equals(NO_API_KEY_ENVIRONMENT_ID)) {
      throw new FeatureHubValidationException("read-only mode needs an API key with an environment id: it names the " +
        "environment in the store");
    }

    this.noopMode = true;
    this.readOnly = true;
    this.apiKeys = Collections.singletonList(apiKey);
    this.realtimeUrl = "";
    this.edgeUrl = "";
    this.serverEvaluation = false;
    this.environmentId = keyEnvironment;
    this.edgeType = EdgeType.REST_PASSIVE;
    this.interval = Duration.ZERO;
    this.edgeUrlQuery = null;
    this.featuresUrl = null;
    this.usageAdapter = new UsageAdapter(repository);
  }

  @Override
  public boolean isReadOnly() {
    return readOnly;
  }

  @Override
  public void sharedStoreAttached(@NotNull RawUpdateFeatureListener store) {
    sharedStores.add(store);
  }

  /**
   * A config from the environment (featurehub-protocol.yaml providers.environment_variables.names.connection):
   * FEATUREHUB_EDGE_URL, and FEATUREHUB_CLIENT_API_KEY, or if that is not set FEATUREHUB_SERVER_API_KEY. The mode
   * comes from FEATUREHUB_CONNECT_TYPE and FEATUREHUB_CONNECT_INTERVAL unless the code chooses one.
   *
   * @throws FeatureHubValidationException if the URL or an API key is not set
   */
  public static EdgeFeatureHubConfig fromEnvironment() {
    final String edgeUrl = FeatureHubEnvironment.get(FeatureHubEnvironment.EDGE_URL);
    String apiKey = FeatureHubEnvironment.get(FeatureHubEnvironment.CLIENT_API_KEY);

    if (apiKey == null) {
      apiKey = FeatureHubEnvironment.get(FeatureHubEnvironment.SERVER_API_KEY);
    }

    if (edgeUrl == null || apiKey == null) {
      throw new FeatureHubValidationException(String.format("%s and %s (or %s) must be set",
        FeatureHubEnvironment.EDGE_URL, FeatureHubEnvironment.CLIENT_API_KEY, FeatureHubEnvironment.SERVER_API_KEY));
    }

    return new EdgeFeatureHubConfig(edgeUrl, apiKey);
  }

  public EdgeFeatureHubConfig(@NotNull String edgeUrl, @NotNull String apiKey) {
    this(edgeUrl, Collections.singletonList(apiKey));
  }

  public EdgeFeatureHubConfig(@NotNull String edgeUrl, @NotNull List<String> apiKeys) {
    this.noopMode = false;
    this.readOnly = false;
    this.apiKeys = apiKeys;

    if (this.apiKeys.isEmpty()) {
      throw new RuntimeException("Cannot use empty list of sdk keys");
    }

    // an empty one counts as not given (featurehub-protocol.yaml providers.validation_errors)
    if (edgeUrl == null || edgeUrl.trim().isEmpty()) {
      throw new FeatureHubValidationException("the FeatureHub Edge URL is empty");
    }

    refuseEscapedHostName(edgeUrl);

    if (apiKeys.stream().anyMatch(k -> k == null || k.trim().isEmpty())) {
      throw new FeatureHubValidationException("the FeatureHub API key is empty");
    }

    serverEvaluation = !FeatureHubConfig.sdkKeyIsClientSideEvaluated(apiKeys);

    // featurehub_edge.request_url.steps: a fragment is never sent
    final int fragment = edgeUrl.indexOf('#');
    if (fragment >= 0) {
      edgeUrl = edgeUrl.substring(0, fragment);
    }

    // a query string on the host is kept, and sent before the SDK's own parameters
    final int query = edgeUrl.indexOf('?');
    if (query >= 0) {
      final String q = edgeUrl.substring(query + 1);
      this.edgeUrlQuery = q.isEmpty() ? null : q;
      edgeUrl = edgeUrl.substring(0, query);
    } else {
      this.edgeUrlQuery = null;
    }

    // every / at the end, then a /features path segment (not a server named features) and the / before it
    edgeUrl = withoutTrailingSlashes(edgeUrl);

    if (edgeUrl.endsWith("/features") && !edgeUrl.endsWith("://features")) {
      edgeUrl = withoutTrailingSlashes(edgeUrl.substring(0, edgeUrl.length() - "/features".length()));
    }

    this.edgeUrl = String.format("%s", edgeUrl);

    realtimeUrl = String.format("%s/features/%s", edgeUrl, apiKeys.get(0));

    usageAdapter = new UsageAdapter(repository);

    // when a usage event comes in of the right type, we should tell the passive edge service to poll (check its cache)
    usageAdapter.registerPlugin(new UsagePlugin() {
      @Override
      public void send(UsageEvent event) {
        if (event instanceof UsageEventWithFeature) {
          passiveRefresh();
        }
      }
    });

    // featurehub-protocol.yaml passive_polling: reading a feature that isn't held asks too, through the same interval
    // check, or a failed first request would be the last (awaiting_features) and a flag made since never seen
    repository.onReadNotHeld(this::passiveRefresh);

    this.featuresUrl = null;

    // as we only use it in streaming, and streaming only supports 1 API key...
    environmentId = environmentIdOf(apiKeys.get(0));
  }

  /**
   * The middle part of "portfolio/environment/key" or the first of "environment/key", otherwise the placeholder
   * (feature-store.yaml store.target.derived.environmentId): it is for FeatureHub to say the key is wrong.
   */
  private static UUID environmentIdOf(@NotNull String apiKey) {
    final String[] parts = apiKey.split("/");

    if (parts.length == 2 || parts.length == 3) {
      try {
        return UUID.fromString(parts[parts.length - 2]);
      } catch (IllegalArgumentException e) {
        // not a FeatureHub environment id
      }
    }

    log.warn("[featurehub-sdk] the API key does not look like a FeatureHub API key, it has no environment id");
    return NO_API_KEY_ENVIRONMENT_ID;
  }

  public UUID getEnvironmentId() {
    return environmentId;
  }

  @Override
  public boolean isClosed() {
    return closed;
  }

  private void checkClosed() {
    if (closed) {
      throw new ConfigurationClosedException();
    }
  }

  @Override
  public FeatureHubConfig registerUsagePlugin(@NotNull UsagePlugin plugin) {
    checkClosed();
    usageAdapter.registerPlugin(plugin);
    return this;
  }

  @Override
  @NotNull
  public String getRealtimeUrl() {
    return realtimeUrl;
  }

  @Override
  @NotNull
  public String apiKey() {
    return apiKeys.isEmpty() ? "" : apiKeys.get(0);
  }

  @Override
  public @NotNull List<String> apiKeys() {
    return apiKeys;
  }

  @Override
  @NotNull
  public String baseUrl() {
    return edgeUrl;
  }

  private static @NotNull String withoutTrailingSlashes(@NotNull String url) {
    int end = url.length();

    while (end > 0 && url.charAt(end - 1) == '/') {
      end--;
    }

    return url.substring(0, end);
  }

  @Override
  public @Nullable String baseUrlQuery() {
    return edgeUrlQuery;
  }

  @Override
  public FeatureHubConfig header(@NotNull String name, @NotNull String value) {
    if (closed) return this;
    if (edgeService != null) {
      log.warn("[featurehub-sdk] header {} added after connecting, it is only sent on later requests", name);
    }
    synchronized (extraHeaders) {
      extraHeaders.put(name, value);
    }
    return this;
  }

  @Override
  public @NotNull Map<String, String> getExtraHeaders() {
    synchronized (extraHeaders) {
      return Collections.unmodifiableMap(new LinkedHashMap<>(extraHeaders));
    }
  }

  @Override
  public @Nullable Duration getPollInterval() {
    return interval;
  }

  /**
   * This provides an async wait to trigger off the client.
   */
  @Override
  public Future<ClientContext> init() {
    checkClosed();
    return startContext();
  }

  /**
   * A read asks a passive client for a refresh. One that fails, a custom EdgeService's included, is logged and the
   * features held are used: it never fails the read (featurehub-protocol.yaml polling_transport.failed_refresh).
   */
  private void passiveRefresh() {
    EdgeService edge = edgeService;
    final ServerEvalFeatureContext context = serverEvalFeatureContext;

    // a server evaluated key asks only with the user's context: a read before it has been given makes no request
    // (featurehub-protocol.yaml providers.initialisation.first_request, conformance first-request-has-context)
    if (serverEvaluation && (context == null || !context.contextGiven())) {
      return;
    }

    if (edgeType != EdgeType.REST_PASSIVE || closed) {
      return;
    }

    if (edge == null) {
      // the connection was closed and replaced by a passive one: a read through a context made before makes it
      // (featurehub-protocol.yaml transport.replaced_connection.carry_on). Never the first connection: init() does that
      if (!edgeMade) {
        return;
      }

      try {
        edge = edge();
      } catch (ConfigurationClosedException e) {
        return;
      }

      // a server evaluated key's new connection has just asked with the user's context
      if (serverEvaluation) {
        return;
      }
    }

    try {
      edge.poll();
    } catch (RuntimeException e) {
      log.warn("[featurehub-sdk] a passive refresh failed ({}), using the features held", SafeLog.error(e));
    }
  }

  @Override
  public void init(long timeout, TimeUnit unit) {
    checkClosed();
    try {
      final Future<ClientContext> futureContext = startContext();
      futureContext.get(timeout, unit);
    } catch (ConfigurationClosedException | FeatureHubValidationException e) {
      // a mistake in the configuration fails, rather than leaving a config that is never ready
      throw e;
    } catch (Exception e) {
      log.warn("[featurehub-sdk] failed to initialise the FeatureHub client: {}", SafeLog.error(e));
    }
  }

  @Override
  public boolean isServerEvaluation() {
    return serverEvaluation;
  }

  /**
   * init(): starts the connection. With a server evaluated key and no attributes yet, it does not say who the user is
   * (featurehub-protocol.yaml providers.context_change.single_context.one_user_enforced.who_the_user_is).
   */
  private Future<ClientContext> startContext() {
    final ClientContext context = newContext();

    if (context instanceof ServerEvalFeatureContext) {
      return ((ServerEvalFeatureContext) context).buildBeforeUser();
    }

    return context instanceof ClientEvalFeatureContext ? ((ClientEvalFeatureContext) context).initialise() :
      context.build();
  }

  @Override
  @NotNull
  public ClientContext newContext() {
    final InternalFeatureRepository repo = repository;

    if (repo == null) {
      checkClosed();
      throw new ConfigurationClosedException();
    }

    // listeners told as the connection is made are told once edgeLock is let go (connection_events.no_locks)
    repo.holdListeners();

    try {
      return contextOn();
    } finally {
      repo.releaseListeners();
    }
  }

  private @NotNull ClientContext contextOn() {
    synchronized (edgeLock) {
      final EdgeService edge = edge();

      if (isServerEvaluation()) {
        if (serverEvalFeatureContext == null) {
          serverEvalFeatureContext = new ServerEvalFeatureContext(repository, edge);
        }

        return serverEvalFeatureContext;
      }

      return new ClientEvalFeatureContext(this, repository, edge);
    }
  }

  /**
   * A host name with a % in it is refused, and nothing of it said: it is most likely a mistyped password
   * (featurehub-protocol.yaml featurehub_edge.request_url.host_name_escapes).
   */
  private static void refuseEscapedHostName(@NotNull String url) {
    if (SafeLog.hostNameHasEscape(url)) {
      throw new FeatureHubValidationException("the FeatureHub URL is not valid: its host name has a % in it");
    }
  }

  /**
   * The edge service, made if there is none yet. Never once closed. One made to replace a closed connection is given
   * the server evaluated context, which carries on with it (featurehub-protocol.yaml transport.replaced_connection
   * .carry_on).
   */
  private @NotNull EdgeService edge() {
    final InternalFeatureRepository repo = repository;

    if (repo == null) {
      checkClosed();
      throw new ConfigurationClosedException();
    }

    // no listener is called while edgeLock is held: what is told as the connection is made is told after
    // (featurehub-protocol.yaml repository.connection_events.no_locks)
    repo.holdListeners();

    try {
      return makeEdge();
    } finally {
      repo.releaseListeners();
    }
  }

  private @NotNull EdgeService makeEdge() {
    synchronized (edgeLock) {
      checkClosed();

      if (edgeService == null) {
        // made in place of one in use, or of one still being made on this thread, whose provider of connections asked
        // for a newer one (repository.connection_events.superseded)
        final boolean replacing = edgeMade || makingDepth > 0;

        // what the new one reports as it is made (an application's own transport can) is its own, and kept
        if (replacing) {
          repository.connectionReplacing();
        }

        // asked once: a provider that gives nothing is not asked again (transport.replaced_connection.own_transport)
        if (gaveNoConnection) {
          throw new FeatureHubValidationException(NO_CONNECTION);
        }

        final EdgeService made;

        repository.makingConnection();
        makingDepth++;

        try {
          made = loadEdgeService(repository).get();
        } catch (RuntimeException | Error e) {
          makingDepth--;
          repository.madeConnection(false);
          throw e;
        }

        makingDepth--;
        // what it reported once a newer one had been made counts only if it is that newer one
        repository.madeConnection(made != null && (edgeService == null || made == edgeService));

        if (made == null) {
          gaveNoConnection = true;
          throw new FeatureHubValidationException(NO_CONNECTION);
        }

        // a listener told of what it reported as it was made (a 403, say) replaced it meanwhile, on this thread: the
        // newest is used, and this one closed unless it is the same object (transport.replaced_connection
        // .starts_afresh). The replacement has done all the rest
        if (edgeService != null) {
          if (made != edgeService) {
            made.close();
          }

          return edgeService;
        }

        edgeService = made;

        if (replacing) {
          // made in place of one that may have stopped for good: it starts afresh, before it is given the context
          // (featurehub-protocol.yaml transport.replaced_connection.starts_afresh)
          repository.connectionReplaced();

          if (serverEvalFeatureContext != null) {
            serverEvalFeatureContext.connectionReplaced(edgeService);
          }
        }

        edgeMade = true;
      }

      return edgeService;
    }
  }

  /**
   * dynamically load an edge service implementation
   */
  @NotNull
  protected Supplier<EdgeService> loadEdgeService(@NotNull InternalFeatureRepository repository) {
    if (noopMode) {
      if (readOnly && sharedStores.isEmpty()) {
        throw new FeatureHubValidationException("read-only mode needs a shared store, such as a Redis store, " +
          "created with this config before it starts: nothing else gives it features");
      }

      if (edgeServiceSupplier == null) {
        edgeServiceSupplier = () -> new NoopEdgeService(this);
      }
      return edgeServiceSupplier;
    }

    if (edgeServiceSupplier == null) {
      chooseMode();

      if (edgeFactory == null) {
        ServiceLoader<FeatureHubClientFactory> loader = ServiceLoader.load(FeatureHubClientFactory.class);
        loader.findFirst().ifPresent(this::setEdge);
      } else {
        setEdge(edgeFactory);
      }
    }

    if (edgeServiceSupplier != null) {
      return edgeServiceSupplier;
    }

    throw new RuntimeException("Unable to find an edge service for featurehub, please include one on classpath.");
  }

  /**
   * featurehub-protocol.yaml providers.environment_variables.mode_selection: a mode chosen in code wins (with
   * FEATUREHUB_CONNECT_INTERVAL still supplying the interval if the code gave none); otherwise
   * FEATUREHUB_CONNECT_TYPE (active, passive or streaming), then FEATUREHUB_CONNECT_INTERVAL alone (active polling),
   * then the default, streaming, for client and server evaluated keys alike (this SDK streams server evaluated keys).
   */
  private void chooseMode() {
    if (featuresUrl != null) {
      chooseSnapshotMode();
      return;
    }

    if (edgeType != null) {
      if (edgeType != EdgeType.STREAMING && interval == null) {
        interval = codeInterval != null ? codeInterval : orDefault(FeatureHubEnvironment.connectInterval());
      }

      return;
    }

    final FeatureHubEnvironment.ConnectType type = FeatureHubEnvironment.connectType();
    final Duration envInterval = FeatureHubEnvironment.connectInterval();

    if (type == FeatureHubEnvironment.ConnectType.ACTIVE || type == FeatureHubEnvironment.ConnectType.PASSIVE) {
      if (envInterval == null) {
        throw new FeatureHubValidationException(String.format("%s=%s needs a poll interval: set %s or give one in code",
          FeatureHubEnvironment.CONNECT_TYPE, type.name().toLowerCase(), FeatureHubEnvironment.CONNECT_INTERVAL));
      }

      edgeType = type == FeatureHubEnvironment.ConnectType.ACTIVE ? EdgeType.REST_ACTIVE : EdgeType.REST_PASSIVE;
      interval = envInterval;
    } else if (type == FeatureHubEnvironment.ConnectType.STREAMING) {
      if (envInterval != null) {
        log.warn("[featurehub-sdk] {} is ignored when streaming", FeatureHubEnvironment.CONNECT_INTERVAL);
      }

      edgeType = EdgeType.STREAMING;
    } else if (envInterval != null) {
      edgeType = EdgeType.REST_ACTIVE;
      interval = envInterval;
    } else {
      edgeType = EdgeType.STREAMING;
    }
  }

  /**
   * Your own server is only polled (featurehub-protocol.yaml providers.default_mode.featuresUrl): actively unless
   * the code or FEATUREHUB_CONNECT_TYPE says passive. Streaming is a validation error.
   */
  private void chooseSnapshotMode() {
    final FeatureHubEnvironment.ConnectType type = edgeType == null ? FeatureHubEnvironment.connectType() : null;

    if (edgeType == EdgeType.STREAMING || type == FeatureHubEnvironment.ConnectType.STREAMING) {
      throw new FeatureHubValidationException("a features URL can only be polled, it can't be streamed");
    }

    if (interval == null) {
      final Duration chosen = codeInterval != null ? codeInterval : FeatureHubEnvironment.connectInterval();

      // no default here, unlike polling FeatureHub: it is your server, so how often to ask it is yours to say
      if (chosen == null) {
        throw new FeatureHubValidationException(String.format("a features URL needs a poll interval: set %s or give " +
          "one in code, e.g. restActive(Duration.ofSeconds(30))", FeatureHubEnvironment.CONNECT_INTERVAL));
      }

      interval = chosen;
    }

    if (edgeType == null) {
      edgeType = type == FeatureHubEnvironment.ConnectType.PASSIVE ? EdgeType.REST_PASSIVE : EdgeType.REST_ACTIVE;
    }
  }

  private static @NotNull Duration orDefault(@Nullable Duration envInterval) {
    return envInterval == null ? DEFAULT_POLL_INTERVAL : envInterval;
  }

  private void setEdge(FeatureHubClientFactory f) {
    if (featuresUrl != null) {
      final Supplier<EdgeService> snapshots = f.createSnapshotEdge(this, repository);
      edgeServiceSupplier = edgeType == EdgeType.REST_PASSIVE
        ? () -> new PassivePollingDelegateEdgeService(snapshots.get(), repository)
        : () -> new ActivePollingDelegateEdgeService(snapshots.get(), repository);
    } else if (edgeType == EdgeType.STREAMING) {
      edgeServiceSupplier = f.createSSEEdge(this, repository);
    } else if (edgeType == EdgeType.REST_PASSIVE) {
      edgeServiceSupplier = () -> new PassivePollingDelegateEdgeService(
        f.createRestEdge(this, repository, intervalSeconds(), false).get(), repository);
    } else {
      edgeServiceSupplier = () -> new ActivePollingDelegateEdgeService(
        f.createRestEdge(this, repository, intervalSeconds(), true).get(),
        repository);
    }
  }

  // the clients read the exact interval from getPollInterval(); this is for clients written before it existed
  private int intervalSeconds() {
    return interval == null ? 0 : (int) Math.max(interval.isZero() ? 0 : 1, interval.getSeconds());
  }

  @Override
  public FeatureHubConfig setRepository(@NotNull FeatureRepository repository) {
    if (closed) return this;
    final InternalFeatureRepository previous = this.repository;
    this.repository = (InternalFeatureRepository) repository;

    if (previous != this.repository) {
      // the usage plugins (the passive refresh on reading a held feature among them) and the refresh on reading a
      // feature that isn't held follow the features to the repository that now holds them
      if (usageAdapter != null) {
        usageAdapter = usageAdapter.moveTo(this.repository);
      }

      if (previous != null) {
        previous.onReadNotHeld(null);
      }

      this.repository.onReadNotHeld(this::passiveRefresh);
    }

    return this;
  }

  @Override
  @Nullable
  public FeatureRepository getRepository() {
    return repository;
  }

  @Override
  public @Nullable InternalFeatureRepository getInternalRepository() {
    return repository;
  }

  @Override
  public FeatureHubConfig setEdgeService(@NotNull Supplier<EdgeService> edgeService) {
    if (closed) return this;
    synchronized (edgeLock) {
      this.edgeServiceSupplier = edgeService;
      this.customEdgeService = true;
      this.gaveNoConnection = false;
    }
    return this;
  }

  @Override
  @Nullable
  public Supplier<EdgeService> getEdgeService() {
    if (closed) return null;
    return loadEdgeService(repository);
  }

  @Override
  public @NotNull RepositoryEventHandler addReadinessListener(@NotNull Consumer<Readiness> readinessListener) {
    checkClosed();
    return repository.addReadinessListener(readinessListener);
  }

  @Override
  public boolean isConnectionFailed() {
    return !closed && repository != null && repository.isConnectionFailed();
  }

  @Override
  public boolean isEnvironmentStale() {
    return !closed && repository != null && repository.isEnvironmentStale();
  }

  @Override
  public @NotNull RepositoryEventHandler addConnectionEventListener(@NotNull Consumer<ConnectionEvent> listener) {
    checkClosed();
    return repository.addConnectionEventListener(listener);
  }

  @Override
  public FeatureHubConfig registerValueInterceptor(boolean allowLockOverride, @NotNull FeatureValueInterceptor interceptor) {
    checkClosed();
    repository.registerValueInterceptor(allowLockOverride, interceptor);
    return this;
  }

  @Override
  public FeatureHubConfig registerValueInterceptor(@NotNull ExtendedFeatureValueInterceptor interceptor) {
    checkClosed();
    repository.registerValueInterceptor(interceptor);
    return this;
  }

  @Override
  public FeatureHubConfig registerRawUpdateFeatureListener(@NotNull RawUpdateFeatureListener listener) {
    checkClosed();
    repository.registerRawUpdateFeatureListener(listener);
    return this;
  }

  @Override
  public FeatureHubConfig recordUsageEvent(UsageEvent event) {
    if (closed) return this;
    repository.recordUsageEvent(event);
    return this;
  }

  @Override
  @NotNull
  public Readiness getReadiness() {
    if (closed) return Readiness.NotReady;
    return repository.getReadiness();
  }

  @Override
  public FeatureHubConfig setJsonConfigObjectMapper(@NotNull JavascriptObjectMapper jsonConfigObjectMapper) {
    if (closed) return this;
    repository.setJsonConfigObjectMapper(jsonConfigObjectMapper);
    return this;
  }

  @Override
  public boolean waitForReady(long timeout, TimeUnit unit) {
    edge().poll();

    long deadlineMs = System.currentTimeMillis() + unit.toMillis(timeout);

    while (!hasFeatures()) {
      // Failed is final
      if (getReadiness() == Readiness.Failed || System.currentTimeMillis() >= deadlineMs) {
        return false;
      }
      try {
        Thread.sleep(200);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }

    return true;
  }

  /**
   * Ready, or stopped for good having received features (featurehub-protocol.yaml providers.initialisation). Stale on
   * its own is a context change, whose features are still to come.
   */
  private boolean hasFeatures() {
    final Readiness readiness = getReadiness();
    return readiness == Readiness.Ready ||
      (readiness == Readiness.Stale && (isConnectionFailed() || isEnvironmentStale()));
  }

  @Override
  public void close() {
    synchronized (edgeLock) {
      if (closed) return;
      closed = true;
    }

    closeEdge();

    sharedStores.forEach(store -> {
      try {
        store.close();
      } catch (Exception e) {
        log.warn("[featurehub-sdk] unable to close a shared store: {}", SafeLog.error(e));
      }
    });
    sharedStores.clear();

    if (testApi != null) {
      log.trace("closing test api");
      testApi.close();
      testApi = null;
    }
    if (usageAdapter != null) {
      usageAdapter.close();
      usageAdapter = null;
    }

    edgeServiceSupplier = null;
    serverEvalFeatureContext = null;
    repository = null;
    ownRepository.configClosed();
  }

  @Override
  public void closeEdge() {
    final EdgeService edge;

    synchronized (edgeLock) {
      edge = edgeService;
      edgeService = null;
    }

    if (edge != null) {
      log.trace("closing edge connection");
      edge.close();
    }
  }

  @Override
  public FeatureHubConfig streaming() {
    if (closed) return this;
    edgeType = EdgeType.STREAMING;
    codeInterval = null;
    interval = null;
    modeChanged();
    return this;
  }

  private enum EdgeType {
    STREAMING, REST_PASSIVE, REST_ACTIVE
  }

  private FeatureHubConfig polling(@NotNull EdgeType type, @Nullable Duration pollInterval) {
    if (closed) return this;

    if (pollInterval != null) {
      FeatureHubEnvironment.validatePollInterval("the poll interval", pollInterval);
    }

    edgeType = type;
    codeInterval = pollInterval;
    interval = null; // chosen as we connect, FEATUREHUB_CONNECT_INTERVAL may supply it
    modeChanged();
    return this;
  }

  // a mode chosen after connecting is used by the next connection (after closeEdge)
  private void modeChanged() {
    if (!customEdgeService) {
      edgeServiceSupplier = null;
    }
  }

  @Override
  public FeatureHubConfig restActive() {
    return polling(EdgeType.REST_ACTIVE, null);
  }

  @Override
  public FeatureHubConfig restActive(int intervalInSeconds) {
    return polling(EdgeType.REST_ACTIVE, Duration.ofSeconds(intervalInSeconds));
  }

  @Override
  public FeatureHubConfig restActive(@NotNull Duration pollInterval) {
    return polling(EdgeType.REST_ACTIVE, pollInterval);
  }

  @Override
  public FeatureHubConfig restPassive(int cacheTimeoutInSeconds) {
    return polling(EdgeType.REST_PASSIVE, Duration.ofSeconds(cacheTimeoutInSeconds));
  }

  @Override
  public FeatureHubConfig restPassive(@NotNull Duration pollInterval) {
    return polling(EdgeType.REST_PASSIVE, pollInterval);
  }

  @Override
  public FeatureHubConfig restPassive() {
    return polling(EdgeType.REST_PASSIVE, null);
  }

  @Override
  public void setEdgeSupplierFactory(FeatureHubClientFactory factory) {
    edgeFactory = factory;
  }

  /**
   * @return true once the mode has been chosen and it is streaming
   */
  boolean isStreaming() {
    return edgeType == EdgeType.STREAMING;
  }
}
