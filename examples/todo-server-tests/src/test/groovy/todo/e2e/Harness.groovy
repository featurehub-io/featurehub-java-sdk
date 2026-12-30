package todo.e2e

import com.fasterxml.jackson.databind.ObjectMapper
import io.featurehub.client.ClientContext
import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.FeatureHubEnvironment
import io.featurehub.client.FeatureState
import io.featurehub.client.FeatureUpdateResult
import io.featurehub.client.Readiness
import io.featurehub.okhttp.TestClient
import io.featurehub.sse.model.FeatureStateUpdate
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * The todo-server tests' harness (todo-server-tests.yaml harness): the feature updater, a client of its own that
 * awaits each change, and the todo server's API. One for the whole run.
 */
class Harness {
  private static final Logger log = LoggerFactory.getLogger(Harness)
  static final NotSet NOT_SET = NotSet.NOT_SET

  static final ObjectMapper json = new ObjectMapper()
  static final OkHttpClient http = new OkHttpClient.Builder().callTimeout(Duration.ofSeconds(10)).build()

  final String appServer = (System.getenv('APP_SERVER_URL') ?: 'http://localhost:8099').replaceAll('/$', '')
  final String edgeUrl = required(FeatureHubEnvironment.EDGE_URL)
  final String apiKey = required(FeatureHubEnvironment.CLIENT_API_KEY)
  final Duration interval = FeatureHubEnvironment.connectInterval()
  final String snapshotUrl = System.getenv('FEATUREHUB_SNAPSHOT_URL')

  final TestClient updater
  final EdgeFeatureHubConfig client

  private static Harness harness

  static synchronized Harness get() {
    if (harness == null) {
      harness = new Harness()
    }

    harness
  }

  private static String required(String name) {
    def value = FeatureHubEnvironment.get(name)
    if (value == null) {
      throw new IllegalStateException("${name} must be set")
    }
    value
  }

  private Harness() {
    updater = new TestClient(new EdgeFeatureHubConfig(edgeUrl, apiKey))

    if (snapshotUrl != null) {
      // the features come from the todo server: FeatureHub -> todo server -> here
      client = EdgeFeatureHubConfig.forFeaturesUrl(snapshotUrl, true)
      client.restActive(interval ?: Duration.ofSeconds(5))
    } else {
      // FEATUREHUB_CONNECT_INTERVAL polls at that interval, otherwise it streams
      client = EdgeFeatureHubConfig.fromEnvironment()
    }

    client.init().get(30, TimeUnit.SECONDS)
    waitForTodoServer()
  }

  /** todo_api: GET /health/readiness until the todo server is ready. */
  private void waitForTodoServer() {
    def deadline = System.currentTimeMillis() + 60_000

    while (System.currentTimeMillis() < deadline) {
      try {
        def response = http.newCall(new Request.Builder().url("${appServer}/health/readiness").build()).execute()
        response.close()
        if (response.code() == 200) return
      } catch (IOException ignored) {
      }
      sleep(1000)
    }

    throw new IllegalStateException("the todo server at ${appServer} is not ready")
  }

  /** awaiting_a_change.timeout */
  long awaitMs() {
    if (interval == null && snapshotUrl == null) return 7_000
    def polling = (interval ?: Duration.ofSeconds(5)).toMillis()
    return polling + 4_000 + (snapshotUrl != null ? polling : 0)
  }

  // ---- the feature updater ----

  FeatureUpdateResult update(String key, FeatureStateUpdate update) {
    def result = updater.updateFeature(key, update)
    log.info('{} {} -> {}', key, update, result)
    result
  }

  /** harness.updates: unlock and set, or make not set, then await it (it MUST succeed). */
  void set(String key, Object value) {
    def change = value.is(NOT_SET) ? new FeatureStateUpdate().lock(false).updateValue(true)
      : new FeatureStateUpdate().lock(false).value(value)
    def result = update(key, change)

    if (result.outcome != FeatureUpdateResult.Outcome.APPLIED && result.outcome != FeatureUpdateResult.Outcome.UNCHANGED) {
      throw new AssertionError("setting ${key} to ${value} failed: ${result}")
    }

    await(key, value, false)
  }

  /** Lock it (no value), resending if the change is lost (awaiting_a_change.lost_updates). */
  void lock(String key, Object value) {
    def change = new FeatureStateUpdate().lock(true)
    def result = update(key, change)
    assert result.success: "locking ${key} failed: ${result}"
    await(key, value, true) { update(key, change) }
  }

  /** awaiting_a_change: until this client sees the value (and lock), re-reading at least every 2 seconds. */
  void await(String key, Object value, Boolean locked, Closure resend = null) {
    def deadline = System.currentTimeMillis() + awaitMs()
    def reads = 0

    while (true) {
      def feature = context().feature(key)

      if (matches(feature, value) && (locked == null || feature.locked == locked)) {
        return
      }

      if (System.currentTimeMillis() > deadline) {
        throw new AssertionError("${key} did not become ${value}${locked == null ? '' : (locked ? ' (locked)' : ' (unlocked)')} " +
          "within ${awaitMs()}ms: it is ${feature.set ? feature.value : 'not set'}, locked ${feature.locked}")
      }

      if (resend != null && ++reads % 3 == 0) {
        resend()
      }

      sleep(500)
    }
  }

  ClientContext context() {
    client.newContext().build().get(10, TimeUnit.SECONDS)
  }

  static boolean matches(FeatureState<?> feature, Object value) {
    if (value.is(NOT_SET)) return !feature.set
    if (!feature.set) return false

    switch (value) {
      case Boolean: return feature.flag == value
      case Number: return feature.number != null && feature.number.compareTo(new BigDecimal(value.toString())) == 0
      default:
        if (feature.type == io.featurehub.sse.model.FeatureValueType.JSON) {
          return json.readTree(feature.rawJson) == json.readTree(value.toString())
        }
        return feature.string == value
    }
  }

  // ---- the todo server ----

  void deleteTodos(String user) {
    call(new Request.Builder().url("${appServer}/todo/${user}").delete().build())
  }

  void addTodo(String user, String title) {
    def body = json.writeValueAsString([id: UUID.randomUUID().toString(), title: title])
    call(new Request.Builder().url("${appServer}/todo/${user}")
      .post(RequestBody.create(body, MediaType.get('application/json'))).build())
  }

  List<String> titles(String user) {
    def response = call(new Request.Builder().url("${appServer}/todo/${user}").build())
    json.readValue(response, List).collect { it.title as String }
  }

  /** harness.list_contains: GET until one title is exactly the one expected, every second for up to 20 seconds. */
  void listContains(String user, String title) {
    def deadline = System.currentTimeMillis() + 20_000
    def seen = []

    while (System.currentTimeMillis() < deadline) {
      seen = titles(user)
      if (seen.contains(title)) return
      sleep(1000)
    }

    throw new AssertionError("the list of ${user} never contained '${title}': it was ${seen}")
  }

  private static String call(Request request) {
    def response = http.newCall(request).execute()

    try {
      if (response.code() >= 300) {
        throw new AssertionError("${request.method()} ${request.url()} answered ${response.code()}")
      }
      response.body()?.string()
    } finally {
      response.close()
    }
  }
}
