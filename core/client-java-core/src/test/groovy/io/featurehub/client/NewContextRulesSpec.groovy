package io.featurehub.client

import io.featurehub.client.TransportLateFeaturesSpec.OwnTransport
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.StrategyAttributeCountryName
import spock.lang.Specification

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.function.Supplier

/**
 * featurehub-protocol.yaml 1.14.0 to 1.21.1 for a server evaluated key, which is for one user: each context change here
 * is that user's own attributes changing.
 *
 * - transport.context_of_features.changed_back (conformance superseded-rejection)
 * - repository.update_rule_new_context, until_then, changed_by_a_listener (new-context-single-update,
 *   context-changed-by-a-listener)
 * - providers.context_change.single_context.one_user_enforced, no_attributes, who_the_user_is (another-user-refused)
 * - providers.initialisation.first_request (first-request-has-context)
 * - providers.context_change.single_context.one_user_enforced.afterwards, providers.initialisation.after_shutdown
 *   (another-user-after-restart, protocol 1.26.0)
 */
class NewContextRulesSpec extends Specification {
  static final UUID id = UUID.fromString('00000000-0000-4000-8000-00000000000c')

  static List<FeatureState> features(String value, long version = 1) {
    [feature(value, version)]
  }

  static FeatureState feature(String value, long version) {
    new FeatureState().id(id).key('kwong-pastry').version(version).type(FeatureValueType.STRING).value(value).l(false)
  }

  ClientFeatureRepository repo = new ClientFeatureRepository(TransportLateFeaturesSpec.direct())
  OwnTransport transport = new OwnTransport(repo)
  ServerEvalFeatureContext ling = new ServerEvalFeatureContext(repo, transport)

  def "after the user's country changes and back, what the first request brings is still for an earlier context"() {
    given:
      ling.userKey('ling').country(StrategyAttributeCountryName.THAILAND).build().get()
      def first = transport.latest
      ling.country(StrategyAttributeCountryName.NEW_ZEALAND).build().get()
      ling.country(StrategyAttributeCountryName.THAILAND).build().get()
      def again = transport.latest
    expect: "the headers are the same, the changes are not"
      first.contextHeader == again.contextHeader
      !first.current
      again.current
    when:
      def applied = first.updateFeatures(features('isaan'), 'own')
    then:
      !applied
      !repo.getFeat('kwong-pastry').exists()
    when:
      again.updateFeatures(features('kohn kaen'), 'own')
    then:
      repo.getFeat('kwong-pastry').string == 'kohn kaen'
  }

  def "the first full set after the user's context changes replaces what is held, whatever its versions"() {
    given:
      ling.userKey('ling').country(StrategyAttributeCountryName.THAILAND).build().get()
      transport.latest.updateFeatures(features('isaan', 5), 'own')
      ling.country(StrategyAttributeCountryName.NEW_ZEALAND).build().get()
    when: "the new context's comes from a cache, at an older version"
      transport.latest.updateFeatures(features('omu&co', 3), 'own')
    then:
      repo.getFeat('kwong-pastry').string == 'omu&co'
      repo.getFeat('kwong-pastry').feature.fs.version == 3
      repo.readiness == Readiness.Ready
    when: "after that, the usual rule"
      transport.latest.updateFeatures(features('chago', 2), 'own')
    then:
      repo.getFeat('kwong-pastry').string == 'omu&co'
  }

  def "until the new context's full set arrives, a single feature or a delete changes nothing, and stores are still told"() {
    given:
      def raw = []
      repo.registerRawUpdateFeatureListener(new RawUpdateFeatureListener() {
        @Override void updateFeature(FeatureState feature, String source) { raw << "update ${feature.value}" }
        @Override void deleteFeature(FeatureState feature, String source) { raw << 'delete' }
        @Override void updateFeatures(List<FeatureState> features, String source) {}
        @Override void close() {}
      })
      ling.userKey('ling').country(StrategyAttributeCountryName.THAILAND).build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      ling.country(StrategyAttributeCountryName.NEW_ZEALAND).build().get()
      def nz = transport.latest
    when:
      nz.updateFeature(feature('tofu', 2), 'own')
      nz.deleteFeature(new FeatureState().id(id).key('kwong-pastry').version(3), 'own')
    then: "the previous context's features are still served"
      repo.getFeat('kwong-pastry').string == 'isaan'
      repo.readiness == Readiness.Stale
      raw == ['update tofu', 'delete']
    when:
      nz.updateFeatures(features('omu&co', 1), 'own')
      nz.updateFeature(feature('char-siu', 2), 'own')
    then:
      repo.getFeat('kwong-pastry').string == 'char-siu'
      repo.readiness == Readiness.Ready
  }

  def "before any full set a single feature is applied as usual"() {
    given:
      ling.userKey('ling').build().get()
    when:
      transport.latest.updateFeature(feature('juad', 1), 'own')
    then:
      repo.getFeat('kwong-pastry').string == 'juad'
  }

  def "a full set whose listener changes the user's plan is the previous plan's, and the new plan's is still awaited"() {
    given:
      def readiness = []
      repo.addReadinessListener({ readiness << it })
      ling.userKey('ling').attr('plan', 'free').build().get()
      def free = transport.latest
      def changed = false
      repo.getFeat('kwong-pastry').addListener({ fs ->
        if (!changed) {
          changed = true
          ling.attr('plan', 'paid').build()
        }
      })
    when:
      free.updateFeatures(features('fwend'), 'own')
    then:
      changed
      repo.readiness == Readiness.Stale
      readiness.last() == Readiness.Stale
    when: "a single feature is still not the paid plan's full set"
      transport.latest.updateFeature(feature('uni', 2), 'own')
    then:
      repo.getFeat('kwong-pastry').string == 'fwend'
    when:
      transport.latest.updateFeatures(features('always wonder', 1), 'own')
    then:
      repo.getFeat('kwong-pastry').string == 'always wonder'
      repo.readiness == Readiness.Ready
  }

  def "early-context-features (requests.early_answer): the plan's full set arriving just before the repository is told of the change leaves it Ready"() {
    given: "ling's free plan is held"
      repo.currentContext('plan=free,userkey=ling')
      repo.updateFeatures(features('isaan'), 'polling')
      assert repo.readiness == Readiness.Ready
    when: "ling's plan changes, and a request made as it changed brings the paid plan's set before contextChanging"
      repo.currentContext('plan=paid,userkey=ling')
      repo.updateFeatures(features('juad', 2), 'polling')
      repo.contextChanging()
    then: "nothing is still awaited, so it is not Stale, and a change of context does not ask for it again"
      repo.readiness == Readiness.Ready
      repo.getFeat('kwong-pastry').string == 'juad'
  }

  def "signing out is a change of user: refused, with no request, and the context is as it was"() {
    given:
      ling.userKey('ling').country(StrategyAttributeCountryName.THAILAND).build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      def requests = transport.receivers.size()
    when:
      ling.clear().country(StrategyAttributeCountryName.NEW_ZEALAND).build().get()
    then:
      def e = thrown(ExecutionException)
      e.cause instanceof AnotherUserException
      !e.cause.message.contains('ling')
      e.cause.message.contains('new')
    and:
      transport.receivers.size() == requests
      ling.context()[BaseClientContext.USER_KEY] == ['ling']
      ling.context()['country'] == [StrategyAttributeCountryName.THAILAND.toString()]
      transport.latest.current
      repo.getFeat('kwong-pastry').string == 'isaan'
      repo.readiness == Readiness.Ready
    when: "the user's own attributes can still change"
      ling.country(StrategyAttributeCountryName.NEW_ZEALAND).build().get()
    then:
      transport.receivers.size() == requests + 1
  }

  def "a context built with no attributes is an anonymous user's, so setting a user key afterwards is refused"() {
    given:
      ling.build().get()
      def requests = transport.receivers.size()
    when:
      ling.userKey('ling').build().get()
    then:
      def e = thrown(ExecutionException)
      e.cause instanceof AnotherUserException
      transport.receivers.size() == requests
      ling.context().isEmpty()
  }

  def "a user key is compared exactly, and the same one is not another user"() {
    given:
      ling.userKey('ling').build().get()
    when:
      ling.userKey('ling').attr('pastry', 'kwong pastry').build().get()
    then:
      noExceptionThrown()
      transport.latest.current
  }

  def "user keys are compared by code unit: a composed \u00e9 and an e followed by U+0301 are two users"() {
    given: "the two look the same, and Unicode says they are equivalent"
      def composed = 'ling-kwong-caf\u00e9'
      def decomposed = 'ling-kwong-cafe\u0301'
      assert java.text.Normalizer.normalize(decomposed, java.text.Normalizer.Form.NFC) == composed
      ling.userKey(composed).build().get()
      def requests = transport.receivers.size()
    when:
      ling.userKey(decomposed).build().get()
    then: "refused, with no request, and neither key in the message"
      def e = thrown(ExecutionException)
      e.cause instanceof AnotherUserException
      !e.cause.message.contains('ling')
      !e.cause.message.contains('caf')
      transport.receivers.size() == requests
      ling.context()[BaseClientContext.USER_KEY] == [composed]
  }

  EdgeFeatureHubConfig serverConfig() {
    def config = new EdgeFeatureHubConfig('http://edge.omu.co',
      'default/a1b2c3d4-0000-4000-8000-000000000001/ling-orm-server-key')
    config.setRepository(repo)
    config.setEdgeService({ transport } as Supplier<EdgeService>)
    config
  }

  def "init() connects before there is a user, so the user key set afterwards is the user's"() {
    given:
      def config = serverConfig()
      config.init().get()
    when:
      config.newContext().userKey('ling').country(StrategyAttributeCountryName.THAILAND).build().get()
    then:
      noExceptionThrown()
      transport.latest.contextHeader.contains('userkey=ling')
      transport.latest.current
  }

  def "start-before-the-user: after init(), the first user key built is the user's, and another after it is refused"() {
    given:
      def config = serverConfig()
      config.init().get()
      config.newContext().userKey('ling').country(StrategyAttributeCountryName.THAILAND).build().get()
    when:
      config.newContext().userKey('ling-kwong-cafe\u0301').build().get()
    then:
      def e = thrown(ExecutionException)
      e.cause instanceof AnotherUserException
      config.newContext().context()[BaseClientContext.USER_KEY] == ['ling']
  }

  def "start-before-the-user: after init(), a build with no attributes makes the user anonymous, so a user key is refused"() {
    given:
      def config = serverConfig()
      config.init().get()
      config.newContext().build().get()
    when:
      config.newContext().userKey('ling').build().get()
    then:
      def e = thrown(ExecutionException)
      e.cause instanceof AnotherUserException
      config.newContext().context().isEmpty()
  }

  def "without init(), building the user's context makes one request, with that context"() {
    given:
      def config = serverConfig()
    when:
      config.newContext().userKey('ling').country(StrategyAttributeCountryName.THAILAND).build().get()
    then:
      transport.receivers.size() == 1
      transport.latest.contextHeader.contains('userkey=ling')
      transport.latest.contextHeader.contains('country=thailand')
  }

  def "another-user-after-restart: a connection closed and started again is still for the same user (#who)"() {
    given: "ling's config holds the features for her free plan"
      def config = serverConfig()
      def ctx = config.newContext().userKey('ling').attr('plan', 'free')
      ctx.build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
    when: "the connection is closed, and another user's context is built while it is"
      config.closeEdge()
      def requests = transport.receivers.size()
      change(ctx).build().get()
    then: "it is refused, with no request, and the features held are unchanged"
      def e = thrown(ExecutionException)
      e.cause instanceof AnotherUserException
      transport.receivers.size() == requests
      ctx.context()[BaseClientContext.USER_KEY] == ['ling']
      repo.getFeat('kwong-pastry').string == 'isaan'
    when: "the connection is started again, and another user's context is built"
      def again = config.restPassive().newContext()
      requests = transport.receivers.size()
      change(again).build().get()
    then: "it is the same context, still ling's, and refused as before"
      def e2 = thrown(ExecutionException)
      e2.cause instanceof AnotherUserException
      again.is(ctx)
      transport.receivers.size() == requests
      again.context()[BaseClientContext.USER_KEY] == ['ling']
      repo.getFeat('kwong-pastry').string == 'isaan'
    when: "ling's own plan changes"
      again.attr('plan', 'paid').build().get()
    then: "that is accepted, and asked for"
      transport.receivers.size() == requests + 1
      transport.latest.contextHeader.contains('plan=paid')
      transport.latest.contextHeader.contains('userkey=ling')
    when: "another user gets a new configuration"
      def otherRepo = new ClientFeatureRepository(TransportLateFeaturesSpec.direct())
      def otherTransport = new OwnTransport(otherRepo)
      def other = new EdgeFeatureHubConfig('http://edge.omu.co',
        'default/a1b2c3d4-0000-4000-8000-000000000001/ling-orm-server-key')
      other.setRepository(otherRepo)
      other.setEdgeService({ otherTransport } as Supplier<EdgeService>)
      change(other.newContext()).build().get()
    then:
      noExceptionThrown()
      otherTransport.receivers.size() == 1
    cleanup:
      config.close()
      other?.close()
    where:
      who                   | change
      'another user key'    | { ClientContext c -> c.userKey('ling-kwong-cafe\u0301') }
      'no user key'         | { ClientContext c -> c.clear().attr('plan', 'free') }
  }

  def "another-user-after-restart: a closed config is not started again, and its context still refuses another user"() {
    given:
      def config = serverConfig()
      def ctx = config.newContext().userKey('ling').attr('plan', 'free')
      ctx.build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      config.close()
      def requests = transport.receivers.size()
    when: "another user's context is built on the context held"
      ctx.userKey('ling-kwong-cafe\u0301').build().get()
    then:
      def e = thrown(ExecutionException)
      e.cause instanceof AnotherUserException
      transport.receivers.size() == requests
      ctx.context()[BaseClientContext.USER_KEY] == ['ling']
    when: "it is started again"
      start(config)
    then: "that fails, saying a new configuration is needed"
      def closed = thrown(ConfigurationClosedException)
      closed.message.contains("create a new one")
    where:
      start << [{ EdgeFeatureHubConfig c -> c.init() }, { EdgeFeatureHubConfig c -> c.init(1, java.util.concurrent.TimeUnit.SECONDS) },
                { EdgeFeatureHubConfig c -> c.newContext() }]
  }

  def "another-user-after-restart: a client evaluated key takes any number of users, before and after a restart"() {
    given:
      EdgeService edge = Mock()
      edge.contextChange(*_) >> CompletableFuture.completedFuture(Readiness.Ready)
      edge.isClientEvaluation() >> true
      def config = new EdgeFeatureHubConfig('http://edge.omu.co',
        'default/a1b2c3d4-0000-4000-8000-000000000001/ling-orm*client-key')
      config.setEdgeService({ edge } as Supplier<EdgeService>)
    when:
      config.newContext().userKey('ling').build().get()
      config.newContext().userKey('orm').build().get()
      config.closeEdge()
      config.restPassive()
      config.newContext().userKey('kornaphat').build().get()
      config.newContext().build().get()
    then:
      noExceptionThrown()
    cleanup:
      config.close()
  }

  def "already-running / user-known-before-initialisation: init() once ling's context is built keeps it, with no request"() {
    given: "ling's context is built with her free plan, and its features held"
      def config = serverConfig()
      config.newContext().userKey('ling').attr('plan', 'free').build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      def requests = transport.receivers.size()
    when:
      config.init().get()
    then: "no request, never an empty context, and the user and features are the same"
      noExceptionThrown()
      transport.receivers.size() == requests
      transport.receivers.every { it.contextHeader == 'plan=free,userkey=ling' }
      config.newContext().context()[BaseClientContext.USER_KEY] == ['ling']
      repo.getFeat('kwong-pastry').string == 'isaan'
      repo.readiness == Readiness.Ready
    when: "another user's context is still refused"
      config.newContext().userKey('ling-kwong-cafe\u0301').build().get()
    then:
      def e = thrown(ExecutionException)
      e.cause instanceof AnotherUserException
      transport.receivers.size() == requests
    cleanup:
      config.close()
  }

  def "already-running: init() once updates have stopped for good keeps ling's context, with no request"() {
    given: "ling's context is built and has features, then FeatureHub stops the connection for good"
      def config = serverConfig()
      config.newContext().userKey('ling').attr('plan', 'free').build().get()
      transport.latest.updateFeatures(features('isaan'), 'own')
      transport.latest.notify(io.featurehub.sse.model.SSEResultState.FAILURE, 'own')
      assert repo.connectionFailed
      def requests = transport.receivers.size()
    when:
      config.init().get()
    then:
      noExceptionThrown()
      transport.receivers.size() == requests
      config.newContext().context()[BaseClientContext.USER_KEY] == ['ling']
      repo.getFeat('kwong-pastry').string == 'isaan'
    when: "another user's context is still refused"
      config.newContext().userKey('ling-kwong-cafe\u0301').build().get()
    then:
      def e = thrown(ExecutionException)
      e.cause instanceof AnotherUserException
      transport.receivers.size() == requests
    cleanup:
      config.close()
  }
}
