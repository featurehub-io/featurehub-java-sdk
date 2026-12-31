package io.featurehub.okhttp

import io.featurehub.client.EdgeFeatureHubConfig
import io.featurehub.client.FeatureHubEnvironment
import io.featurehub.client.FeatureStateUtils
import io.featurehub.client.Readiness
import spock.lang.Specification

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * featurehub-protocol.yaml conformance context-and-sha-match and superseded-rejection, polling and streaming, against a
 * real local server that records every request. A server evaluated key is for one user: ling, whose own plan changes.
 * Java works out the SHA as it makes the header, so there is no slow SHA to try.
 *
 * Checked to fail when the header is read apart from the SHA: polling does. Streaming can't show it, as build() is
 * synchronized and makes the connection within it, and a connection carries its header and SHA together, so no
 * other change can come between reading them.
 */
class ContextChangeRequestsSpec extends Specification {
  static final String KEY = 'default/a1b2c3d4-0000-4000-8000-000000000001/ling'

  ServerSocket server
  List<Socket> sockets = new CopyOnWriteArrayList<>()
  // each request: its x-featurehub header, its contextSha and the plan it asked for
  List<Map<String, String>> requests = new CopyOnWriteArrayList<>()
  // how long to hold back each plan's answer, in ms, and the status to answer with instead of features
  Map<String, Long> delays = new ConcurrentHashMap<>()
  Map<String, Integer> statuses = new ConcurrentHashMap<>()
  EdgeFeatureHubConfig config

  def setup() {
    server = new ServerSocket(0, 100, InetAddress.getLoopbackAddress())
    Thread.start('context-change-edge') {
      try {
        while (true) {
          def socket = server.accept()
          sockets << socket
          Thread.start { answer(socket) }
        }
      } catch (Exception ignored) {}
    }
  }

  def cleanup() {
    config?.close()
    server?.close()
    sockets.each { it.close() }
  }

  void answer(Socket socket) {
    try {
      def input = socket.inputStream
      def reader = new BufferedReader(new InputStreamReader(input, 'ISO-8859-1'))
      def target = reader.readLine().split(' ')[1]
      String header = null
      String line
      while ((line = reader.readLine()) != null && !line.isEmpty()) {
        if (line.toLowerCase().startsWith('x-featurehub:')) {
          header = line.substring('x-featurehub:'.length()).trim()
        }
      }
      def sha = (target =~ /[?&]contextSha=([^&]*)/).with { it.find() ? it.group(1) : null }
      def plan = header == null ? 'none' : (URLDecoder.decode(header, 'UTF-8') =~ /plan=([^,]*)/)
        .with { it.find() ? it.group(1) : 'none' }
      requests << [header: header, sha: sha, plan: plan]
      Thread.sleep(delays.getOrDefault(plan, 0L))
      def out = socket.outputStream
      def features = "[{\"id\":\"a1b2c3d4-0000-4000-8000-0000000000f1\",\"key\":\"whose\",\"version\":1," +
        "\"type\":\"STRING\",\"value\":\"$plan\",\"l\":false}]"
      if (statuses.containsKey(plan)) {
        out.write("HTTP/1.1 ${statuses[plan]} Rejected\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes('UTF-8'))
      } else if (target.startsWith('/features/')) {
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\n\r\n" +
          "event: features\nid: 1\ndata: ${features}\n\n").getBytes('UTF-8'))
        out.flush()
        // then quiet, until the client drops it
        while (input.read() >= 0) {}
      } else {
        def body = "[{\"id\":\"a1b2c3d4-0000-4000-8000-000000000001\",\"features\":${features}}]".getBytes('UTF-8')
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n" +
          "Connection: close\r\n\r\n").getBytes('UTF-8'))
        out.write(body)
      }
      out.flush()
    } catch (Exception ignored) {
    } finally {
      socket.close()
    }
  }

  EdgeFeatureHubConfig config(String transport) {
    config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
    transport == 'polling' ? config.restPassive(180) : config.streaming()
    config
  }

  def "context-and-sha-match: every request's contextSha is the SHA-256 of its own x-featurehub header (#transport)"() {
    given:
      config(transport)
      def ctx = config.newContext().userKey('ling').attr('plan', 'paid').build().get(5, TimeUnit.SECONDS)
    when: "the plan changes to free and at once to paid, then with 1 to 30 ms between the changes"
      [0, 0, 0, 1, 2, 3, 5, 8, 10, 15, 20, 30].each { gap ->
        // the change to free is made on another thread, so the change to paid can come while it is being sent
        def free = new java.util.concurrent.CompletableFuture()
        Thread.start { free.complete(ctx.attr('plan', 'free').build()) }
        if (gap) { Thread.sleep(gap) }
        def paid = ctx.attr('plan', 'paid').build()
        free.get(15, TimeUnit.SECONDS).get(15, TimeUnit.SECONDS)
        paid.get(15, TimeUnit.SECONDS)
        ctx.attr('plan', 'paid').build().get(15, TimeUnit.SECONDS)
      }
    then: "requests for both plans were made, and each, abandoned or not, has its own header's SHA"
      requests*.plan.toSet() == ['free', 'paid'] as Set
      requests.every { it.header != null && it.sha == FeatureStateUtils.contextSha(it.header) }
      ctx.feature('whose').string == 'paid'
    where:
      transport << ['polling', 'streaming']
  }

  def "changed_by_a_listener: ling's plan changes to paid, and a listener told Stale changes it to gold there and then: gold is the last asked for, and its features read (#transport, #executor)"() {
    given:
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      if (executor == 'direct') {
        config.setRepository(new io.featurehub.client.ClientFeatureRepository(
          [execute: { Runnable r -> r.run() }, submit: { Object task -> def f = new java.util.concurrent.FutureTask(task); f.run(); f },
           isShutdown: { false }, shutdownNow: { -> [] }] as java.util.concurrent.ExecutorService))
      }
      switch (transport) {
        case 'active': config.restActive(Duration.ofSeconds(180)); break
        case 'passive': config.restPassive(Duration.ofSeconds(180)); break
        default: config.streaming()
      }
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get(5, TimeUnit.SECONDS)
      waitFor { ling.feature('whose').string == 'free' }
      def once = new java.util.concurrent.atomic.AtomicBoolean()
      config.addReadinessListener({ rd ->
        if (rd == Readiness.Stale && once.compareAndSet(false, true)) {
          ling.attr('plan', 'gold').build()
        }
      })
    when:
      ling.attr('plan', 'paid').build()
      waitFor { ling.feature('whose').string == 'gold' }
      Thread.sleep(500)
    then:
      once.get()
      requests.last().plan == 'gold'
      ling.feature('whose').string == 'gold'
    cleanup:
      FeatureHubEnvironment.setSource(null)
    where:
      [transport, executor] << [['active', 'passive', 'streaming'], ['direct', 'threads']].combinations()
  }

  def "superseded-rejection: a #status to the free plan's request after the plan changed to paid stops nothing (#transport)"() {
    given:
      config(transport)
      def ctx = config.newContext().userKey('ling').attr('plan', 'trial').build().get(5, TimeUnit.SECONDS)
      delays['free'] = 800L
      statuses['free'] = status
    when: "the free plan's request is in flight, the plan changes to paid, and then free is rejected"
      def free = ctx.attr('plan', 'free').build()
      Thread.sleep(200)
      def paid = ctx.attr('plan', 'paid').build()
      paid.get(15, TimeUnit.SECONDS)
      free.get(15, TimeUnit.SECONDS)
      Thread.sleep(1000) // the free plan's answer has come
    then: "the paid plan was asked for and its features are held"
      requests*.plan.contains('paid')
      ctx.feature('whose').string == 'paid'
      config.readiness == Readiness.Ready
      !config.connectionFailed
      !config.environmentStale
    where:
      transport   | status
      'polling'   | 403
      'polling'   | 236
      'streaming' | 403
      'streaming' | 236
  }

  def "superseded-rejection: when the paid plan's request is rejected too, connection_failed is raised (#transport)"() {
    given:
      config(transport)
      def ctx = config.newContext().userKey('ling').attr('plan', 'trial').build().get(5, TimeUnit.SECONDS)
      delays['free'] = 800L
      statuses['free'] = 403
      statuses['paid'] = 403
    when:
      def free = ctx.attr('plan', 'free').build()
      Thread.sleep(200)
      ctx.attr('plan', 'paid').build().get(15, TimeUnit.SECONDS)
      free.get(15, TimeUnit.SECONDS)
      Thread.sleep(1000)
    then: "connection_failed is raised; the features held for trial are still served, Stale"
      requests*.plan.contains('paid')
      config.connectionFailed
      config.readiness == Readiness.Stale
    where:
      transport << ['polling', 'streaming']
  }

  def "first-request-has-context: flags read before the first build and while each context is on its way (#mode #interval s)"() {
    given: "a slow server, and ling's context not built yet"
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      mode == 'passive' ? config.restPassive(interval) : (mode == 'active' ? config.restActive(interval) : config.streaming())
      delays['paid'] = 600L
      delays['free'] = 600L
      def ctx = config.newContext()
      def reads = { 5.times { ctx.feature('whose').string; ctx.isEnabled('whose'); Thread.sleep(20) } }
    when: "flags are read, not held, before the first build, while it is on its way, held, and through a plan change"
      reads()
      def paid = ctx.userKey('ling').attr('plan', 'paid').build()
      reads()
      paid.get(15, TimeUnit.SECONDS)
      reads()
      def free = ctx.attr('plan', 'free').build()
      reads()
      free.get(15, TimeUnit.SECONDS)
      reads()
    then: "each context made one request, or stream, with its own context, and no read made one without it"
      requests.every { it.header != null && it.sha == FeatureStateUtils.contextSha(it.header) }
      requests*.plan == ['paid', 'free']
      ctx.feature('whose').string == 'free'
    where:
      mode        | interval
      'passive'   | 0
      'passive'   | 180
      'active'    | 0
      'active'    | 180
      'streaming' | 0
  }

  def "replaced-connection-carries-on: ling's context carries on with a passive connection that replaces the closed one (#run)"() {
    given: "ling's context has features from a stream"
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      config.streaming()
      def ctx = config.newContext().userKey('ling').attr('plan', 'free').build().get(5, TimeUnit.SECONDS)
      assert ctx.feature('whose').string == 'free'
    when: "the connection is closed and replaced by one that polls passively"
      config.closeEdge()
      if (run == 'changed while closed') { ctx.attr('plan', 'paid').build().get(5, TimeUnit.SECONDS) }
      config.restPassive(Duration.ofSeconds(1))
      def before = requests.size()
      def value = ctx.feature('whose').string
      waitFor { requests.size() > before }
      Thread.sleep(300)
      value = ctx.feature('whose').string
      def first = requests[before]
    then: "its first request has ling's current context, and its features are read through the old context"
      first.header == "plan=${run == 'changed while closed' ? 'paid' : 'free'},userkey=ling"
      first.sha == FeatureStateUtils.contextSha(first.header)
      value == (run == 'changed while closed' ? 'paid' : 'free')
      requests.size() == before + 1
    when: "the interval passes and a flag is read, or ling's plan changes, through the old context"
      Thread.sleep(1200)
      if (run == 'plan changes') {
        ctx.attr('plan', 'paid').build().get(5, TimeUnit.SECONDS)
      } else {
        ctx.feature('whose').string
        waitFor { requests.size() > before + 1 }
      }
      Thread.sleep(300)
    then: "exactly one more request, with the context it should have"
      requests.size() == before + 2
      requests[before + 1].header == "plan=${run == 'read' ? 'free' : 'paid'},userkey=ling"
      run == 'read' || ctx.feature('whose').string == 'paid'
    cleanup:
      FeatureHubEnvironment.setSource(null)
    where:
      run << ['read', 'plan changes', 'changed while closed']
  }

  def "replaced-connection-carries-on: ling's plan changed while closed, and the new connection's first request fails: Stale, not Ready"() {
    given: "ling's context has the free plan's features from a stream"
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      config.streaming()
      def ctx = config.newContext().userKey('ling').attr('plan', 'free').build().get(5, TimeUnit.SECONDS)
      assert ctx.feature('whose').string == 'free'
    when: "the connection is closed, ling's plan changes to paid, and the passive connection's request for paid fails"
      statuses.paid = 503
      config.closeEdge()
      ctx.attr('plan', 'paid').build().get(5, TimeUnit.SECONDS)
      config.restPassive(Duration.ofSeconds(1))
      def before = requests.size()
      ctx.feature('whose').string
      waitFor { requests.size() > before }
      Thread.sleep(500)
    then: "the request was for paid, and as the features held are free's it is not Ready"
      requests[before].plan == 'paid'
      config.readiness != Readiness.Ready
      config.readiness == Readiness.Stale
    cleanup:
      FeatureHubEnvironment.setSource(null)
  }

  def "same_context: a store's features make ling Ready, the first request fails, and building the same context again asks again (#mode 0)"() {
    given: "a store has brought features, and ling's first request will fail"
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      statuses.free = 503
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      mode == 'active' ? config.restActive(0) : config.restPassive(0)
      config.internalRepository.updateFeatures([new io.featurehub.sse.model.FeatureState()
        .id(UUID.fromString('a1b2c3d4-0000-4000-8000-0000000000f1')).key('whose').version(1)
        .type(io.featurehub.sse.model.FeatureValueType.STRING).value('stored').l(false)], 'local-yaml-store')
    when: "ling's context is built, and its request fails"
      def ctx = config.newContext().userKey('ling').attr('plan', 'free')
      ctx.build().get(5, TimeUnit.SECONDS)
      waitFor { requests.size() == 1 }
      Thread.sleep(200)
    then: "the store's features stay in use"
      ctx.feature('whose').string == 'stored'
    when: "FeatureHub answers again, and the same context is built again"
      statuses.remove('free')
      ctx.build().get(5, TimeUnit.SECONDS)
      waitFor { requests.size() == 2 }
      waitFor { ctx.feature('whose').string == 'free' }
    then: "it asked again, for ling's context"
      requests[1].header == 'plan=free,userkey=ling'
      config.readiness == Readiness.Ready
    cleanup:
      FeatureHubEnvironment.setSource(null)
    where:
      mode << ['active', 'passive']
  }

  def "same_context: ling's answered connection is rejected and replaced, the new one's first request is a 503, and building the same context again asks once more (#mode 0)"() {
    given: "ling's context has been answered"
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      mode == 'active' ? config.restActive(0) : config.restPassive(0)
      def ctx = config.newContext().userKey('ling').attr('plan', 'free')
      ctx.build().get(5, TimeUnit.SECONDS)
      waitFor { ctx.feature('whose').string == 'free' }
    when: "the connection is rejected and replaced, and the new one's first request gets a 503"
      config.internalRepository.notify(io.featurehub.sse.model.SSEResultState.FAILURE, 'test')
      statuses.free = 503
      config.closeEdge()
      config.init().get(5, TimeUnit.SECONDS)
      waitFor { requests.size() == 2 }
      Thread.sleep(200)
    then:
      requests[1].plan == 'free'
    when: "FeatureHub answers again, and the same context is built again"
      statuses.remove('free')
      ctx.build().get(5, TimeUnit.SECONDS)
      waitFor { requests.size() == 3 }
      Thread.sleep(200)
    then: "it asked once more, for ling's context, and is Ready"
      requests.size() == 3
      requests[2].header == 'plan=free,userkey=ling'
      config.readiness == Readiness.Ready
    when: "built again once it has answered"
      ctx.build().get(5, TimeUnit.SECONDS)
      Thread.sleep(200)
    then: "nothing is asked"
      requests.size() == 3
    cleanup:
      FeatureHubEnvironment.setSource(null)
    where:
      mode << ['active', 'passive']
  }

  def "initialised_again: a client evaluated key with an interval of 0 whose request succeeded, initialised again, makes no request, nor does a context built (#mode 0)"() {
    given:
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY + '*client-key')
      mode == 'active' ? config.restActive(0) : config.restPassive(0)
      config.init().get(5, TimeUnit.SECONDS)
      waitFor { config.readiness == Readiness.Ready }
      def before = requests.size()
    when:
      config.init().get(5, TimeUnit.SECONDS)
      Thread.sleep(300)
      config.newContext().build().get(5, TimeUnit.SECONDS)
      Thread.sleep(300)
    then:
      requests.size() == before
      config.readiness == Readiness.Ready
    cleanup:
      FeatureHubEnvironment.setSource(null)
    where:
      mode << ['active', 'passive']
  }

  def "initialised_again: a client evaluated key with an interval of 0 whose one request got a 503 asks once more when initialised again, and not after that (#mode 0)"() {
    given: "the first request gets a 503"
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      statuses.none = 503
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY + '*client-key')
      mode == 'active' ? config.restActive(0) : config.restPassive(0)
      config.init().get(5, TimeUnit.SECONDS)
      waitFor { requests.size() == 1 }
      Thread.sleep(300)
    when: "a context is built, which need not ask"
      config.newContext().userKey('ling').attr('plan', 'free').build().get(5, TimeUnit.SECONDS)
      Thread.sleep(300)
    then:
      requests.size() == 1
    when: "FeatureHub is back, and the application initialises again"
      statuses.remove('none')
      config.init().get(5, TimeUnit.SECONDS)
      waitFor { config.readiness == Readiness.Ready }
    then: "one more request, and its features are read"
      requests.size() == 2
      config.newContext().feature('whose').string == 'none'
    when: "initialised once more, and another context built"
      config.init().get(5, TimeUnit.SECONDS)
      config.newContext().build().get(5, TimeUnit.SECONDS)
      Thread.sleep(300)
    then: "none"
      requests.size() == 2
    cleanup:
      FeatureHubEnvironment.setSource(null)
    where:
      mode << ['active', 'passive']
  }

  def "no_locks: a listener told of ling's features reads a flag once the passive interval has passed, and does not wait for itself"() {
    given:
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      config.restPassive(Duration.ofSeconds(1))
      def ctx = config.newContext().userKey('ling').attr('plan', 'free')
      def readMs = null
      def done = new java.util.concurrent.CountDownLatch(1)
      config.addReadinessListener({ r ->
        if (r == Readiness.Ready && readMs == null) {
          readMs = -1
          Thread.sleep(1100)
          def started = System.nanoTime()
          ctx.feature('whose').string
          readMs = (System.nanoTime() - started) / 1_000_000
          done.countDown()
        }
      })
    when:
      ctx.build().get(5, TimeUnit.SECONDS)
      done.await(10, TimeUnit.SECONDS)
      waitFor { requests.size() == 2 }
    then: "the read made a request, and waited no more than a second"
      readMs >= 0
      readMs <= 1000
      requests.size() == 2
    cleanup:
      FeatureHubEnvironment.setSource(null)
  }

  def "a listener told of ling's free features changes ling's own plan to paid once the polling interval has passed (#mode)"() {
    given:
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      mode == 'passive' ? config.restPassive(Duration.ofSeconds(1)) : config.restActive(Duration.ofSeconds(1))
      def ctx = config.newContext().userKey('ling').attr('plan', 'free')
      def changedMs = null
      def done = new java.util.concurrent.CountDownLatch(1)
      config.addReadinessListener({ r ->
        if (r == Readiness.Ready && changedMs == null) {
          changedMs = -1
          Thread.sleep(1100)
          def started = System.nanoTime()
          ctx.attr('plan', 'paid').build().get(5, TimeUnit.SECONDS)
          changedMs = (System.nanoTime() - started) / 1_000_000
          done.countDown()
        }
      })
    when:
      ctx.build().get(5, TimeUnit.SECONDS)
      done.await(10, TimeUnit.SECONDS)
      waitFor { ctx.feature('whose').string == 'paid' }
    then: "it asked for paid, and paid's features are read"
      changedMs >= 0
      requests.findAll { it.plan == 'paid' }.size() >= 1
      requests.find { it.plan == 'paid' }.header == 'plan=paid,userkey=ling'
      ctx.feature('whose').string == 'paid'
      config.readiness == Readiness.Ready
    cleanup:
      FeatureHubEnvironment.setSource(null)
    where:
      mode << ['passive', 'active']
  }

  def "replaced-connection-carries-on: a client evaluated context carries on with a passive connection that replaces the closed one"() {
    given:
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY + '*client-key')
      config.streaming()
      def ctx = config.newContext().userKey('ling').build().get(5, TimeUnit.SECONDS)
      waitFor { ctx.feature('whose').string == 'none' }
    when:
      config.closeEdge()
      config.restPassive(Duration.ofSeconds(1))
      def before = requests.size()
      ctx.feature('whose').string
      waitFor { requests.size() > before }
      Thread.sleep(1200)
      ctx.feature('whose').string
      waitFor { requests.size() > before + 1 }
      Thread.sleep(300)
    then: "one request at once and one more once the interval has passed, and the features are read"
      requests.size() == before + 2
      ctx.feature('whose').string == 'none'
    cleanup:
      FeatureHubEnvironment.setSource(null)
  }

  def "already-running: init() again, once the passive interval has passed, makes no request, and only ling's plan change does (#features)"() {
    given: "ling's context has the free plan's features, polling passively every second"
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      config.restPassive(Duration.ofSeconds(1))
      def ctx = config.newContext().userKey('ling').attr('plan', 'free')
      if (features == 'features came after init() timed out') {
        delays.free = 1500L
        ctx.build()
        config.init(200, TimeUnit.MILLISECONDS)
        assert config.readiness != Readiness.Ready
        waitFor { config.readiness == Readiness.Ready }
      } else {
        ctx.build().get(5, TimeUnit.SECONDS)
      }
      assert ctx.feature('whose').string == 'free'
      Thread.sleep(1200)
      def before = requests.size()
    when: "it is initialised again, and another user's context is built"
      config.init().get(5, TimeUnit.SECONDS)
      def refused = false
      try {
        config.newContext().userKey('ling-kwong-cafe\u0301').build().get(5, TimeUnit.SECONDS)
      } catch (java.util.concurrent.ExecutionException e) {
        refused = e.cause instanceof io.featurehub.client.AnotherUserException
      }
      Thread.sleep(300)
    then: "no request, and it is still ling's"
      requests.size() == before
      refused
      config.newContext().is(ctx)
      ctx.context()['userkey'] == ['ling']
    when: "ling's plan changes to paid and a flag is read"
      ctx.attr('plan', 'paid').build().get(5, TimeUnit.SECONDS)
      def value = ctx.feature('whose').string
      Thread.sleep(300)
    then: "exactly one request, with paid"
      requests.size() == before + 1
      requests[before].header == 'plan=paid,userkey=ling'
      value == 'paid'
    cleanup:
      FeatureHubEnvironment.setSource(null)
    where:
      features << ['features came with the build', 'features came after init() timed out']
  }

  def "already-running (what_reconnects): init() after closeEdge() makes the new connection, with one request for ling's current context (#transport)"() {
    given:
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      transport == 'polling' ? config.restPassive(Duration.ofSeconds(1)) : config.streaming()
      def ctx = config.newContext().userKey('ling').attr('plan', 'free').build().get(5, TimeUnit.SECONDS)
      assert ctx.feature('whose').string == 'free'
    when: "only the connection is closed, ling's plan changes while it is, and it is initialised again twice"
      config.closeEdge()
      ctx.attr('plan', 'paid').build().get(5, TimeUnit.SECONDS)
      def before = requests.size()
      config.init().get(5, TimeUnit.SECONDS)
      waitFor { ctx.feature('whose').string == 'paid' }
      config.init().get(5, TimeUnit.SECONDS)
      Thread.sleep(300)
    then: "one request, with ling's current context, and nothing more"
      requests.size() == before + 1
      requests[before].header == 'plan=paid,userkey=ling'
      ctx.feature('whose').string == 'paid'
    cleanup:
      FeatureHubEnvironment.setSource(null)
    where:
      transport << ['polling', 'streaming']
  }

  def "already-running: a client evaluated key initialised again makes no request, whatever contexts are built (#transport)"() {
    given:
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY + '*client-key')
      transport == 'polling' ? config.restPassive(Duration.ofSeconds(1)) : config.streaming()
      config.init().get(5, TimeUnit.SECONDS)
      waitFor { config.readiness == Readiness.Ready }
      Thread.sleep(1200)
      def before = requests.size()
      def connections = sockets.size()
    when:
      config.init().get(5, TimeUnit.SECONDS)
      config.newContext().userKey('ling').attr('plan', 'free').build().get(5, TimeUnit.SECONDS)
      config.newContext().userKey('orm').attr('plan', 'paid').build().get(5, TimeUnit.SECONDS)
      config.newContext().build().get(5, TimeUnit.SECONDS)
      config.init().get(5, TimeUnit.SECONDS)
      Thread.sleep(300)
    then: "the same connection, and no request"
      requests.size() == before
      sockets.size() == connections
      config.readiness == Readiness.Ready
    cleanup:
      FeatureHubEnvironment.setSource(null)
    where:
      transport << ['polling', 'streaming']
  }

  def "passive-read-as-a-request-ends: flags read without a pause make no request but the first and the plan change's (interval #interval)"() {
    given: "ling's flags are read on another thread, without a pause, while her requests are made and answered"
      FeatureHubEnvironment.setSource({ it == 'FEATUREHUB_TEST_POLLING' ? 'true' : null })
      config = new EdgeFeatureHubConfig("http://127.0.0.1:${server.localPort}", KEY)
      config.restPassive(interval)
      delays.free = 200L
      delays.paid = 200L
      def ctx = config.newContext().userKey('ling').attr('plan', 'free')
      def reading = true
      def reader = Thread.start {
        while (reading) { ctx.feature('whose').string }
      }
    when:
      ctx.build().get(5, TimeUnit.SECONDS)
      Thread.sleep(300)
      ctx.attr('plan', 'paid').build().get(5, TimeUnit.SECONDS)
      Thread.sleep(500)
      reading = false
      reader.join(2000)
    then: "one request for each, and no other"
      requests*.plan == ['free', 'paid']
      ctx.feature('whose').string == 'paid'
    cleanup:
      reading = false
      FeatureHubEnvironment.setSource(null)
    where:
      interval << [180, 0]
  }

  static void waitFor(Closure<Boolean> condition) {
    def deadline = System.currentTimeMillis() + 5000
    while (!condition() && System.currentTimeMillis() < deadline) { Thread.sleep(20) }
  }
}
