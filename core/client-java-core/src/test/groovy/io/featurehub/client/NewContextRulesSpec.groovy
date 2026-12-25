package io.featurehub.client

import io.featurehub.client.TransportLateFeaturesSpec.OwnTransport
import io.featurehub.sse.model.FeatureState
import io.featurehub.sse.model.FeatureValueType
import io.featurehub.sse.model.StrategyAttributeCountryName
import spock.lang.Specification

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
}
