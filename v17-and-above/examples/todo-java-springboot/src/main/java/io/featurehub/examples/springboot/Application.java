package io.featurehub.examples.springboot;

import io.featurehub.client.EdgeFeatureHubConfig;
import io.featurehub.client.FeatureHubConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class Application {
  @Value("${featurehub.url}")
  String edgeUrl;
  @Value("${featurehub.apiKey}")
  String apiKey;

  public static void main(String[] args) {
    SpringApplication.run(Application.class, args);
  }

  @Bean
  public FeatureHubConfig featureHubConfig() {
    FeatureHubConfig config = new EdgeFeatureHubConfig(edgeUrl, apiKey);

    // this server handles many users: a server-evaluated key is for one user, always
    if (config.isServerEvaluation()) {
      throw new IllegalStateException("this server handles many users, so it needs a client-evaluated API key "
        + "(one with a *): a server-evaluated key is for one user");
    }

    config.streaming().init();

    return config;
  }

}
