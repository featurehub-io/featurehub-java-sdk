package io.featurehub.client

import io.featurehub.client.TransportLateFeaturesSpec.OwnTransport
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.SSEResultState
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Future
import java.util.function.Supplier

/**
 * featurehub-protocol.yaml 1.28.6 transport.replaced_connection.starts_afresh (conformance
 * replaced-connection-starts-afresh): a connection made in place of one that stopped for good (a 403, a 236 or
 * edge.stale) is not stopped. The flags are cleared as it is made, Failed becomes NotReady, the features held stay in
 * use and readiness stays Stale until its full set makes it Ready. Closing alone, or a connection that cannot be made,
 * clears nothing. Java makes the new connection with init() or newContext() after closeEdge(), or with a flag read when
 * polling passively (the client tests cover that). A server evaluated key is for one user: ling, whose plan changes.
 */
class StartsAfreshSpec extends Specification {
  static final UUID id = UUID.fromString('00000000-0000-4000-8000-00000000000e')

  ClientFeatureRepository repo = new ClientFeatureRepository(TransportLateFeaturesSpec.direct())
  OwnTransport transport = new OwnTransport(repo)
  EdgeFeatureHubConfig config
  List<ConnectionEvent> events = new CopyOnWriteArrayList<>()
  List<Readiness> readiness = new CopyOnWriteArrayList<>()

  static List<FeatureState> features(String value) {
    [new FeatureState().id(id).key('kwong-pastry').version(1).type(FeatureValueType.STRING).value(value).l(false)]
  }

  def setup() {
    config = new EdgeFeatureHubConfig('http://edge.omu.co',
      'default/a1b2c3d4-0000-4000-8000-000000000001/ling-orm-server-key')
    config.setRepository(repo)
    config.setEdgeService({ transport } as Supplier<EdgeService>)
    config.addConnectionEventListener({ events << it })
    config.addReadinessListener({ readiness << it })
  }

  def cleanup() {
    config.close()
  }

  static void stop(FeatureReceiver receiver, String how) {
    how == '403' ? receiver.notify(SSEResultState.FAILURE, 'own') : receiver.markEnvironmentStale()
  }

  static ConnectionEvent event(String how) {
    how == '403' ? ConnectionEvent.ConnectionFailed : ConnectionEvent.EnvironmentStale
  }

  def "after #how, the connection made in place of the closed one starts afresh (#reconnect)"() {
    given: "ling has the free plan's features, and the connection is stopped for good"
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      stop(transport.latest, how)
      assert config.readiness == Readiness.Stale
      assert events == [event(how)]
    when: "it is only closed"
      config.closeEdge()
    then: "nothing is cleared"
      config.connectionFailed || config.environmentStale
      config.readiness == Readiness.Stale
    when: "another connection is made in its place"
      def requests = transport.receivers.size()
      reconnect == 'init()' ? config.init() : config.newContext()
    then: "both flags are cleared, readiness is Stale, the features held are read, and ling's context is asked for"
      !config.connectionFailed
      !config.environmentStale
      config.readiness == Readiness.Stale
      ling.feature('kwong-pastry').string == 'isaan'
      transport.receivers.size() == requests + 1
      transport.latest.contextHeader == 'plan=free,userkey=ling'
    when: "its features arrive"
      transport.latest.updateFeatures(features('omu&co'), 'own')
    then:
      config.readiness == Readiness.Ready
      ling.feature('kwong-pastry').string == 'omu&co'
    when: "ling's plan changes"
      ling.attr('plan', 'paid').build().get()
      transport.latest.updateFeatures(features('char-siu'), 'own')
    then: "it is asked for, and its features read"
      transport.receivers.size() == requests + 2
      transport.latest.contextHeader == 'plan=paid,userkey=ling'
      ling.feature('kwong-pastry').string == 'char-siu'
      config.readiness == Readiness.Ready
    when: "the new connection is stopped too"
      stop(transport.latest, how)
    then: "the listeners are told once more"
      events == [event(how), event(how)]
      config.readiness == Readiness.Stale
    where:
      how            | reconnect
      '403'          | 'init()'
      '403'          | 'newContext()'
      '236'          | 'init()'
      'edge.stale'   | 'newContext()'
  }

  def "a 403 before any features: Failed, then NotReady with the new connection, then Ready with its features"() {
    given:
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      transport.latest.notify(SSEResultState.FAILURE, 'own')
      assert config.readiness == Readiness.Failed
    when:
      config.closeEdge()
      config.init()
    then:
      config.readiness == Readiness.NotReady
      !config.connectionFailed
    when:
      transport.latest.updateFeatures(features('isaan'), 'own')
    then:
      config.readiness == Readiness.Ready
      readiness == [Readiness.NotReady, Readiness.Failed, Readiness.NotReady, Readiness.Ready]
      ling.feature('kwong-pastry').string == 'isaan'
  }

  def "ling's plan changed while the connection was stopped: the new connection's first request has it"() {
    given:
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      transport.latest.notify(SSEResultState.FAILURE, 'own')
      ling.attr('plan', 'paid').build().get()
      def requests = transport.receivers.size()
    when:
      config.closeEdge()
      config.init()
    then:
      transport.receivers.size() == requests + 1
      transport.latest.contextHeader == 'plan=paid,userkey=ling'
  }

  def "a connection that cannot be made clears nothing"() {
    given:
      def made = 0
      config.setEdgeService({ if (made++ > 0) { throw new IllegalStateException('kohn kaen') }; transport } as Supplier<EdgeService>)
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      transport.latest.notify(SSEResultState.FAILURE, 'own')
    when:
      config.closeEdge()
      config.init()
    then:
      thrown(IllegalStateException)
      config.connectionFailed
      config.readiness == Readiness.Stale
      events == [ConnectionEvent.ConnectionFailed]
  }

  def "listeners-still-true: the first listener told of a #how replaces the connection, so the second is not told of it (#features)"() {
    given: "two connection listeners and two readiness listeners; the first of each told the connection stopped replaces it"
      def second = new CopyOnWriteArrayList<ConnectionEvent>()
      def secondReadiness = new CopyOnWriteArrayList<Readiness>()
      def replaced = false
      def replace = { if (!replaced) { replaced = true; config.closeEdge(); config.init() } }
      config.addReadinessListener({ r -> if (r == Readiness.Failed && action == 'replaces') replace() })
      config.addReadinessListener({ secondReadiness << it })
      config.addConnectionEventListener({ e -> if (action == 'replaces') replace() })
      config.addConnectionEventListener({ second << it })
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      if (features == 'features held') { transport.latest.updateFeatures(features('isaan'), 'own') }
    when:
      stop(transport.latest, how)
    then: "the second is told nothing that is no longer so"
      second == (action == 'replaces' ? [] : [event(how)])
      !secondReadiness.contains(Readiness.Failed) || action != 'replaces'
      secondReadiness.last() == config.readiness
    when: "the new connection stops too"
      stop(transport.latest, how)
    then: "the second is told once"
      second == (action == 'replaces' ? [event(how)] : [event(how)])
      secondReadiness.last() == config.readiness
    where:
      how          | features           | action
      '403'        | 'features held'    | 'replaces'
      'edge.stale' | 'features held'    | 'replaces'
      '403'        | 'no features yet'  | 'replaces'
      '403'        | 'features held'    | 'does nothing'
  }

  // an application's own transport that runs onAttributes as it is given the context's attributes
  static class Hooked extends OwnTransport {
    Closure onAttributes = {}
    volatile boolean closed
    Hooked(InternalFeatureRepository repository) { super(repository) }
    @Override void contextAttributes(Map<String, List<String>> attributes) { onAttributes() }
    @Override void close() { closed = true }
  }

  // a new transport each time the config makes one, so which one has ling's context can be told
  List<Hooked> madeTransports() {
    def made = new CopyOnWriteArrayList<Hooked>()
    config.setEdgeService({ def t = new Hooked(repo); made << t; t } as Supplier<EdgeService>)
    made
  }

  def "g: an application's transport that reports a #how while it is being made keeps it (#stoppedBefore)"() {
    given: "ling has features, and the first connection is #stoppedBefore"
      def made = 0
      config.setEdgeService({
        if (made++ > 0) { how == '403' ? repo.notify(SSEResultState.FAILURE, 'own') : repo.markEnvironmentStale() }
        transport
      } as Supplier<EdgeService>)
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      if (stoppedBefore == 'stopped') stop(transport.latest, how)
    when: "it is closed, and the new one reports that it has stopped as it is made"
      config.closeEdge()
      config.init()
    then: "the new connection's stop is kept, and the listeners told of it"
      how == '403' ? config.connectionFailed : config.environmentStale
      config.readiness == Readiness.Stale
      events == (stoppedBefore == 'stopped' ? [event(how), event(how)] : [event(how)])
    where:
      how          | stoppedBefore
      '403'        | 'running'
      '403'        | 'stopped'
      'edge.stale' | 'running'
      'edge.stale' | 'stopped'
  }

  def "h: a readiness listener that replaces the connection again when told NotReady leaves ling's context on the newest"() {
    given: "the first connection is rejected before any features"
      def made = madeTransports()
      def replaced = false
      config.addReadinessListener({ r ->
        if (r == Readiness.NotReady && made.size() == 2 && !replaced) { replaced = true; config.closeEdge(); config.init() }
      })
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      made.last().latest.notify(SSEResultState.FAILURE, 'own')
      assert config.readiness == Readiness.Failed
    when: "it is replaced, and a listener told NotReady replaces it again"
      config.closeEdge()
      config.init()
    then: "ling's context is on the third connection, which has asked for it"
      made.size() == 3
      ling.edgeService.is(made[2])
      made[2].latest.contextHeader == 'plan=free,userkey=ling'
    when: "its features arrive"
      made[2].latest.updateFeatures(features('omu&co'), 'own')
    then:
      config.readiness == Readiness.Ready
      ling.feature('kwong-pastry').string == 'omu&co'
    when: "ling's plan changes (protocol 1.28.9)"
      ling.attr('plan', 'paid').build().get()
      made[2].latest.updateFeatures(features('char-siu'), 'own')
    then: "the newest connection asks for it, and no other is made"
      made.size() == 3
      made[2].latest.contextHeader == 'plan=paid,userkey=ling'
      ling.feature('kwong-pastry').string == 'char-siu'
  }

  def "d: ling's plan changes from free to paid as the connection is being replaced: the new connection asks for paid"() {
    given:
      def made = madeTransports()
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      made[0].latest.updateFeatures(features('isaan'), 'own')
    when: "the plan change starts with the old connection, and the connection is replaced before it is sent"
      def old = made[0]
      old.onAttributes = { if (made.size() == 1) { config.closeEdge(); config.edge() } }
      ling.attr('plan', 'paid').build().get()
    then: "the new connection asks for paid, and ling's context is on it"
      made.size() == 2
      made[1].latest.contextHeader == 'plan=paid,userkey=ling'
      ling.edgeService.is(made[1])
    when:
      made[1].latest.updateFeatures(features('char-siu'), 'own')
    then:
      ling.feature('kwong-pastry').string == 'char-siu'
  }

  // an application's own transport whose first request fails
  static class FailsFirst extends Hooked {
    int asked
    String how
    FailsFirst(InternalFeatureRepository repository, String how) { super(repository); this.how = how }
    @Override
    Future<Readiness> contextChange(String newHeader, String contextSha) {
      def answer = super.contextChange(newHeader, contextSha)
      if (asked++ > 0) return answer
      if (how == 'throws') throw new IllegalStateException('kwong pastry is closed')
      def failed = new CompletableFuture<Readiness>()
      failed.completeExceptionally(new IOException('kwong pastry is closed'))
      failed
    }
  }

  def "an application's own replacement whose first request #how is still told ling's context again"() {
    given: "ling has features"
      def made = []
      config.setEdgeService({ def t = made ? new FailsFirst(repo, how) : new Hooked(repo); made << t; t } as Supplier<EdgeService>)
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      made[0].latest.updateFeatures(features('isaan'), 'own')
    when: "the connection is replaced by one whose first request fails"
      config.closeEdge()
      try { config.init() } catch (Exception ignored) {}
    then:
      made.size() == 2
      ling.feature('kwong-pastry').string == 'isaan'
    when: "ling's context is built again, unchanged"
      try { ling.build().get() } catch (Exception ignored) {}
    then: "the new connection is asked for it again"
      made[1].asked == 2
      made[1].latest.contextHeader == 'plan=free,userkey=ling'
    when: "its features arrive, and ling's plan then changes"
      made[1].latest.updateFeatures(features('omu&co'), 'own')
      ling.attr('plan', 'paid').build().get()
    then:
      ling.feature('kwong-pastry').string == 'omu&co'
      made[1].asked == 3
      made[1].latest.contextHeader == 'plan=paid,userkey=ling'
      made.size() == 2
    where:
      how << ['throws', 'fails']
  }

  def "ling's plan goes free, paid, free while the connection is stopped, and it is replaced: the new one asks for free"() {
    given:
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      transport.latest.notify(SSEResultState.FAILURE, 'own')
    when:
      ling.attr('plan', 'paid').build().get()
      ling.attr('plan', 'free').build().get()
      def requests = transport.receivers.size()
      config.closeEdge()
      config.init()
    then:
      transport.receivers.size() == requests + 1
      transport.latest.contextHeader == 'plan=free,userkey=ling'
    when:
      transport.latest.updateFeatures(features('omu&co'), 'own')
    then:
      config.readiness == Readiness.Ready
      ling.feature('kwong-pastry').string == 'omu&co'
  }

  def "ling's plan changes while the connection is Failed before any features: the replacement asks for the new plan"() {
    given:
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      transport.latest.notify(SSEResultState.FAILURE, 'own')
      assert config.readiness == Readiness.Failed
    when:
      ling.attr('plan', 'paid').build().get()
    then: "it is only recorded"
      config.readiness == Readiness.Failed
    when:
      def requests = transport.receivers.size()
      config.closeEdge()
      config.init()
    then:
      config.readiness == Readiness.NotReady
      transport.receivers.size() == requests + 1
      transport.latest.contextHeader == 'plan=paid,userkey=ling'
    when:
      transport.latest.updateFeatures(features('char-siu'), 'own')
    then:
      config.readiness == Readiness.Ready
      ling.feature('kwong-pastry').string == 'char-siu'
  }

  def "replaced-while-being-made: a connection reports a 403 as it is made and a listener replaces it at once: the newest is used, and the older closed (#same)"() {
    given: "ling has features"
      def made = new CopyOnWriteArrayList<Hooked>()
      def shared = new Hooked(repo)
      config.setEdgeService({
        def t = same == 'one object' ? shared : new Hooked(repo)
        made << t
        if (made.size() == 2) repo.notify(SSEResultState.FAILURE, 'own')
        t
      } as Supplier<EdgeService>)
      def replaced = false
      config.addConnectionEventListener({ e ->
        if (e == ConnectionEvent.ConnectionFailed && !replaced) { replaced = true; config.closeEdge(); config.init() }
      })
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      made[0].latest.updateFeatures(features('isaan'), 'own')
    when: "it is replaced by one that reports a 403 as it is made"
      config.closeEdge()
      made.each { it.closed = false } // the first is closed here, which with one object is the same one
      config.init()
    then: "the listener's replacement is the one in use, the failure is cleared, and the one that failed is closed"
      made.size() == 3
      replaced
      !config.connectionFailed
      ling.edgeService.is(made[2])
      made[2].latest.contextHeader == 'plan=free,userkey=ling'
      // listeners are told once the connection is made and edgeLock let go (no_locks), so the listener's is an ordinary
      // replacement: with one object, its own closeEdge() closed it before the supplier gave it again
      same == 'one object' || (made[1].closed && !made[2].closed)
    when: "ling's plan changes"
      def asked = made[2].receivers.size()
      def askedOlder = made[1].receivers.size()
      ling.attr('plan', 'paid').build().get()
    then: "only the newest is asked"
      made[2].receivers.size() == asked + 1
      made[2].latest.contextHeader == 'plan=paid,userkey=ling'
      same == 'one object' || made[1].receivers.size() == askedOlder
    where:
      same << ['new objects', 'one object']
  }

  def "a replacement that brings features and then throws as it is made leaves the connection failed, and readiness Stale"() {
    given:
      def made = 0
      config.setEdgeService({
        if (made++ > 0) {
          repo.receiverFor('plan=free,userkey=ling').updateFeatures(features('omu&co'), 'own')
          throw new IllegalStateException('kohn kaen')
        }
        transport
      } as Supplier<EdgeService>)
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      transport.latest.notify(SSEResultState.FAILURE, 'own')
    when:
      config.closeEdge()
      config.init()
    then:
      thrown(IllegalStateException)
      config.connectionFailed
      config.readiness == Readiness.Stale
  }

  def "a 403 before any features, then a store brings some: Failed stays, the replacement makes it Stale, not NotReady, and its features Ready"() {
    given:
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      transport.latest.notify(SSEResultState.FAILURE, 'own')
      assert config.readiness == Readiness.Failed
    when: "a store brings features"
      repo.updateFeatures(features('isaan'), 'redis-store')
    then: "they are read, and Failed is final for that connection"
      config.readiness == Readiness.Failed
      ling.feature('kwong-pastry').string == 'isaan'
    when: "the connection is replaced"
      config.closeEdge()
      config.init()
    then:
      config.readiness == Readiness.Stale
      ling.feature('kwong-pastry').string == 'isaan'
    when:
      transport.latest.updateFeatures(features('omu&co'), 'own')
    then:
      config.readiness == Readiness.Ready
      readiness == [Readiness.NotReady, Readiness.Failed, Readiness.Stale, Readiness.Ready]
  }

  def "own_transport: a provider of connections that returns nothing is asked once, and what asked for it fails"() {
    given:
      def asked = 0
      config.setEdgeService({ asked++; null } as Supplier<EdgeService>)
    when:
      config.init()
    then:
      thrown(RuntimeException)
      asked == 1
    when: "it is started again"
      config.init()
    then: "it is not asked again"
      thrown(RuntimeException)
      asked == 1
  }

  def "listeners-still-true: the first listener's replacement cannot be made, so the second is still told of the failure (#threads)"() {
    given:
      def pool = threads == 'threads' ? java.util.concurrent.Executors.newFixedThreadPool(2) : null
      def threadedRepo = pool ? new ClientFeatureRepository(pool) : repo
      def threadedTransport = new OwnTransport(threadedRepo)
      def made = 0
      def cfg = new EdgeFeatureHubConfig('http://edge.omu.co',
        'default/a1b2c3d4-0000-4000-8000-000000000001/ling-orm-server-key')
      cfg.setRepository(threadedRepo)
      cfg.setEdgeService({ if (made++ > 0) throw new IllegalStateException('kohn kaen'); threadedTransport } as Supplier<EdgeService>)
      def second = new CopyOnWriteArrayList<ConnectionEvent>()
      cfg.addConnectionEventListener({ e -> if (made == 1) { cfg.closeEdge(); cfg.init() } })
      cfg.addConnectionEventListener({ second << it })
      def ling = cfg.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      threadedTransport.latest.updateFeatures(features('isaan'), 'own')
    when:
      threadedTransport.latest.notify(SSEResultState.FAILURE, 'own')
      def until = System.currentTimeMillis() + 5000
      while (second.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(5)
    then:
      made == 2
      cfg.connectionFailed
      second == [ConnectionEvent.ConnectionFailed]
    cleanup:
      cfg?.close()
      pool?.shutdownNow()
    where:
      threads << ['no threads', 'threads']
  }

  def "no_locks: a listener told of a failure #when has another thread replace the connection, change ling's plan and read a flag, and waits for it (#executor)"() {
    given:
      def pool = executor == 'threads' ? new ClientFeatureRepository() : null
      def threadedRepo = pool ?: repo
      def made = new CopyOnWriteArrayList<Hooked>()
      def cfg = new EdgeFeatureHubConfig('http://edge.omu.co',
        'default/a1b2c3d4-0000-4000-8000-000000000001/ling-orm-server-key')
      cfg.setRepository(threadedRepo)
      cfg.setEdgeService({
        def t = new Hooked(threadedRepo)
        made << t
        if (made.size() == 2 && when == 'while it is being made') threadedRepo.notify(SSEResultState.FAILURE, 'own')
        t
      } as Supplier<EdgeService>)
      def ling = cfg.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      made[0].latest.updateFeatures(features('isaan'), 'own')
      def other = null
      def finished = new java.util.concurrent.CountDownLatch(1)
      def read = null
      def finishedWhileWaiting = false
      def listened = new java.util.concurrent.CountDownLatch(1)
      cfg.addConnectionEventListener({ e ->
        if (e == ConnectionEvent.ConnectionFailed && other == null) {
          other = Thread.start {
            cfg.closeEdge()
            cfg.init()
            ling.attr('plan', 'paid').build().get(5, java.util.concurrent.TimeUnit.SECONDS)
            read = ling.feature('kwong-pastry').string
            finished.countDown()
          }
          other.join(5000)
          finishedWhileWaiting = !other.alive
          listened.countDown()
        }
      })
    when:
      def failing = Thread.start {
        if (when == 'later') {
          made[0].latest.notify(SSEResultState.FAILURE, 'own')
        } else {
          cfg.closeEdge()
          cfg.init()
        }
      }
      def done = finished.await(8, java.util.concurrent.TimeUnit.SECONDS)
      listened.await(8, java.util.concurrent.TimeUnit.SECONDS)
      failing.join(8000)
    then: "nothing waits for good: the other thread finished while the listener waited"
      done
      finishedWhileWaiting
      !failing.alive
      read == 'isaan'
      made.last().latest.contextHeader == 'plan=paid,userkey=ling'
    cleanup:
      cfg?.close()
    where:
      when                     | executor
      'later'                  | 'no threads'
      'later'                  | 'threads'
      'while it is being made' | 'no threads'
      'while it is being made' | 'threads'
  }

  // an application's own transport whose answers come only when the test gives them
  static class Pending extends Hooked {
    List<CompletableFuture<Readiness>> answers = new CopyOnWriteArrayList<>()
    Pending(InternalFeatureRepository repository) { super(repository) }
    @Override
    Future<Readiness> contextChange(String newHeader, String contextSha) {
      super.contextChange(newHeader, contextSha)
      def answer = new CompletableFuture<Readiness>()
      answers << answer
      answer
    }
  }

  def "same_context: once FeatureHub has answered ling's context, building it again asks nothing; after only a store's features it asks again"() {
    given:
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      def asked = transport.receivers.size()
    when: "only a store has brought features"
      repo.updateFeatures(features('isaan'), 'redis-store')
      ling.build().get()
    then: "it asks again"
      transport.receivers.size() == asked + 1
    when: "FeatureHub answers, and the same context is built again, twice"
      transport.latest.updateFeatures(features('omu&co'), 'own')
      ling.build().get()
      config.init().get()
    then: "nothing is asked"
      transport.receivers.size() == asked + 1
      ling.feature('kwong-pastry').string == 'omu&co'
    when: "ling's plan changes"
      ling.attr('plan', 'paid').build().get()
    then:
      transport.receivers.size() == asked + 2
  }

  def "same_context: building ling's context again while its request is in flight waits for that request, and asks nothing"() {
    given: "a repository that waits on its own threads, so build() returns before the answer"
      def threadedRepo = new ClientFeatureRepository()
      def pending = new Pending(threadedRepo)
      def cfg = new EdgeFeatureHubConfig('http://edge.omu.co',
        'default/a1b2c3d4-0000-4000-8000-000000000001/ling-orm-server-key')
      cfg.setRepository(threadedRepo)
      cfg.setEdgeService({ pending } as Supplier<EdgeService>)
      def ling = cfg.newContext().userKey('ling').attr('plan', 'free')
      def first = ling.build()
    when:
      def again = ling.build()
      Thread.sleep(100)
    then: "nothing more is asked, and it is waiting"
      pending.answers.size() == 1
      !again.done
    when: "the request is answered"
      pending.latest.updateFeatures(features('omu&co'), 'own')
      pending.answers[0].complete(Readiness.Ready)
    then:
      again.get(5, java.util.concurrent.TimeUnit.SECONDS).is(ling)
      first.get(5, java.util.concurrent.TimeUnit.SECONDS).is(ling)
      pending.answers.size() == 1
    cleanup:
      cfg?.close()
  }

  def "superseded: a connection that finishes being made after a newer one leaves the newer one in use, with its state, and is closed"() {
    given: "ling has features, and the connection stopped"
      def made = new CopyOnWriteArrayList<Hooked>()
      config.setEdgeService({
        def t = new Hooked(repo)
        made << t
        // the second, as it is made, has a newer one made first
        if (made.size() == 2) { config.closeEdge(); config.init() }
        t
      } as Supplier<EdgeService>)
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      made[0].latest.updateFeatures(features('isaan'), 'own')
      made[0].latest.notify(SSEResultState.FAILURE, 'own')
    when:
      config.closeEdge()
      config.init()
    then: "the newer one, made third, is in use and asked for ling's context; the second is closed"
      made.size() == 3
      ling.edgeService.is(made[2])
      made[2].latest.contextHeader == 'plan=free,userkey=ling'
      made[1].closed
      !made[2].closed
      !config.connectionFailed
      config.readiness == Readiness.Stale
    when: "the newer one's features arrive"
      made[2].latest.updateFeatures(features('omu&co'), 'own')
    then:
      config.readiness == Readiness.Ready
      ling.feature('kwong-pastry').string == 'omu&co'
  }

  def "superseded: what a connection reports as it is still being made, once a newer one has been made, is ignored (#reports, #same)"() {
    given: "ling has features, and the connection is replaced"
      def made = new CopyOnWriteArrayList<Hooked>()
      def shared = new Hooked(repo)
      config.setEdgeService({
        def t = same == 'one object' ? shared : new Hooked(repo)
        made << t
        // the second, as it is made, has a newer one made first, and then reports
        if (made.size() == 2) {
          def mine = repo.receiverFor('plan=free,userkey=ling')
          config.closeEdge()
          config.init()
          made[2].latest.updateFeatures(features('omu&co'), 'own')
          if (reports == 'features') repo.updateFeatures(features('juad')*.version(2), 'own')
          if (reports == 'a 403') repo.notify(SSEResultState.FAILURE, 'own')
          if (reports == 'edge.stale') repo.markEnvironmentStale()
          if (reports == 'one feature') repo.updateFeature(features('juad')[0].version(2), 'own')
          if (reports == 'features through its receiver') mine.updateFeatures(features('juad')*.version(2), 'own')
        }
        t
      } as Supplier<EdgeService>)
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      made[0].latest.updateFeatures(features('isaan'), 'own')
    when:
      config.closeEdge()
      made.each { it.closed = false }
      config.init()
    then: "with new objects, the newer one's state and features are unchanged; with one object its reports count"
      made.size() == 3
      ling.edgeService.is(made[2])
      config.connectionFailed == (same == 'one object' && reports == 'a 403')
      config.environmentStale == (same == 'one object' && reports == 'edge.stale')
      ling.feature('kwong-pastry').string ==
        (same == 'one object' && reports in ['features', 'one feature', 'features through its receiver'] ? 'juad' : 'omu&co')
      config.readiness == (same == 'one object' && reports in ['a 403', 'edge.stale'] ? Readiness.Stale : Readiness.Ready)
      same == 'one object' || (made[1].closed && !made[2].closed)
    where:
      [reports, same] << [['features', 'one feature', 'features through its receiver', 'a 403', 'edge.stale'], ['new objects', 'one object']].combinations()
  }

  def "same_context: an empty set is FeatureHub's answer, so building ling's context again asks nothing"() {
    given:
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      def asked = transport.receivers.size()
    when: "FeatureHub answers with no features, and the same context is built again"
      transport.latest.updateFeatures([], 'own')
      ling.build().get()
    then:
      transport.receivers.size() == asked
      config.readiness == Readiness.Ready
  }

  def "same_context: only the connection in use has answered: after ling's answered connection is rejected and replaced, and the new one's first request #how, building again asks once more"() {
    given: "ling's context has been answered"
      def made = new CopyOnWriteArrayList<Hooked>()
      config.setEdgeService({
        def t = made.isEmpty() ? new Hooked(repo) : new FailsFirst(repo, how)
        made << t
        t
      } as Supplier<EdgeService>)
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      made[0].latest.updateFeatures(features('isaan'), 'own')
    when: "the connection is rejected, and replaced by one whose first request fails"
      made[0].latest.notify(SSEResultState.FAILURE, 'own')
      config.closeEdge()
      try { config.init().get() } catch (Exception ignored) {}
    then:
      made.size() == 2
      made[1].receivers.size() == 1
    when: "the same context is built again"
      try { ling.build().get() } catch (Exception ignored) {}
    then: "it is asked once more"
      made[1].receivers.size() == 2
      made[1].latest.contextHeader == 'plan=free,userkey=ling'
    when: "it answers, and the context is built again"
      made[1].latest.updateFeatures(features('omu&co'), 'own')
      ling.build().get()
    then: "nothing more is asked"
      made[1].receivers.size() == 2
      ling.feature('kwong-pastry').string == 'omu&co'
    where:
      how << ['throws', 'fails its result']
  }

  // brings the context's full set, and then throws or fails its result, the first time it is told a context
  static class AnswersThenFails extends Hooked {
    int asked
    String how
    AnswersThenFails(InternalFeatureRepository repository, String how) { super(repository); this.how = how }
    @Override
    Future<Readiness> contextChange(String newHeader, String contextSha) {
      def answer = super.contextChange(newHeader, contextSha)
      if (asked++ > 0) return answer
      latest.updateFeatures(features('omu&co'), 'own')
      if (how == 'throws') throw new IllegalStateException('kwong pastry is closed')
      def failed = new CompletableFuture<Readiness>()
      failed.completeExceptionally(new IOException('kwong pastry is closed'))
      failed
    }
  }

  def "same_context: a connection of the application's own that brings ling's full set and then #how has answered: building the same context again asks nothing (#which)"() {
    given:
      def made = new CopyOnWriteArrayList<Hooked>()
      config.setEdgeService({
        def t = which == 'the first connection' || !made.isEmpty() ? new AnswersThenFails(repo, how) : new Hooked(repo)
        made << t
        t
      } as Supplier<EdgeService>)
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      if (which == 'a replacement') {
        ling.build().get()
        made[0].latest.updateFeatures(features('isaan'), 'own')
        config.closeEdge()
        try { config.init().get() } catch (Exception ignored) {}
      } else {
        try { ling.build().get() } catch (Exception ignored) {}
      }
      def asked = made[-1].receivers.size()
    expect:
      asked == 1
      ling.feature('kwong-pastry').string == 'omu&co'
    when: "the same context is built again"
      try { ling.build().get() } catch (Exception ignored) {}
    then: "nothing is asked"
      made[-1].receivers.size() == 1
      ling.feature('kwong-pastry').string == 'omu&co'
    when: "ling's own plan changes"
      ling.attr('plan', 'paid').build()
    then: "that is asked for"
      made[-1].receivers.size() == 2
      made[-1].latest.contextHeader == 'plan=paid,userkey=ling'
    where:
      [how, which] << [['throws', 'fails its result'], ['the first connection', 'a replacement']].combinations()
  }

  def "a listener that replaces the connection #times times when told it failed leaves only the newest open, and in use"() {
    given:
      def made = madeTransports()
      def replaced = false
      config.addConnectionEventListener({ e ->
        if (e == ConnectionEvent.ConnectionFailed && !replaced) {
          replaced = true
          times.times { config.closeEdge(); config.init() }
        }
      })
      def ling = config.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      made[0].latest.updateFeatures(features('isaan'), 'own')
    when:
      made[0].latest.notify(SSEResultState.FAILURE, 'own')
    then:
      made.size() == times + 1
      made[0..-2].every { it.closed }
      !made[-1].closed
      ling.edgeService.is(made[-1])
      made[-1].latest.contextHeader == 'plan=free,userkey=ling'
    when: "ling's plan changes"
      def before = made[0..-2].collect { it.receivers.size() }
      ling.attr('plan', 'paid').build().get()
    then: "only the newest is asked"
      made[-1].latest.contextHeader == 'plan=paid,userkey=ling'
      made[0..-2].collect { it.receivers.size() } == before
    where:
      times << [2, 3, 5]
  }

  def "listeners held back while one repository makes a connection are that repository's: another's are told at once"() {
    given:
      def other = new ClientFeatureRepository(TransportLateFeaturesSpec.direct())
      def told = []
      other.addReadinessListener({ told << it })
      told.clear()
      def mine = []
      repo.addReadinessListener({ mine << it })
      mine.clear()
    when: "this repository holds its listeners, and both get features"
      repo.holdListeners()
      other.updateFeatures(features('isaan'), 'own')
      repo.updateFeatures(features('omu&co'), 'own')
    then: "the other's listener has been told, and this one's waits"
      told == [Readiness.Ready]
      mine == []
    when:
      repo.releaseListeners()
    then:
      mine == [Readiness.Ready]
  }

  def "a listener told Stale as ling's plan changes to paid changes it to gold there and then: paid is not asked for after gold, nor its features used (#executor)"() {
    given:
      def r = executor == 'direct' ? repo : new ClientFeatureRepository()
      def own = new OwnTransport(r)
      def cfg = new EdgeFeatureHubConfig('http://edge.omu.co',
        'default/a1b2c3d4-0000-4000-8000-000000000001/ling-orm-server-key')
      cfg.setRepository(r)
      cfg.setEdgeService({ own } as Supplier<EdgeService>)
      def ling = cfg.newContext().userKey('ling').attr('plan', 'free')
      ling.build().get()
      own.latest.updateFeatures(features('free'), 'own')
      def changed = new java.util.concurrent.CountDownLatch(1)
      def once = new java.util.concurrent.atomic.AtomicBoolean()
      cfg.addReadinessListener({ rd ->
        if (rd == Readiness.Stale && once.compareAndSet(false, true)) {
          ling.attr('plan', 'gold').build()
          changed.countDown()
        }
      })
    when:
      ling.attr('plan', 'paid').build()
      changed.await(5, java.util.concurrent.TimeUnit.SECONDS)
      Thread.sleep(200)
    then: "the last asked for is gold"
      own.receivers.last().contextHeader == 'plan=gold,userkey=ling'
    when: "paid's answer and then gold's arrive"
      def paid = own.receivers.find { it.contextHeader == 'plan=paid,userkey=ling' }
      paid?.updateFeatures(features('paid')*.version(2), 'own')
      own.latest.updateFeatures(features('gold')*.version(3), 'own')
    then:
      ling.feature('kwong-pastry').string == 'gold'
    when: "paid's answer comes after gold's"
      paid?.updateFeatures(features('paid')*.version(4), 'own')
    then: "it is not used"
      ling.feature('kwong-pastry').string == 'gold'
    cleanup:
      cfg?.close()
    where:
      executor << ['direct', 'threads']
  }
}
