package io.featurehub.examples.quarkus;

import io.featurehub.client.FeatureHubConfig;
import io.featurehub.client.Readiness;

import io.quarkus.runtime.Startup;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;

/**
 * This follows our Java recommendation patterns to return a 503 until you have features. If the connection to the
 * feature server permanently goes down after that, the last features keep being used, so this keeps serving.
 */
@Path("/health")
public class HealthResource {
  private final FeatureHubConfig config;

  @Inject
  public HealthResource(FeatureHubConfig config) {
    this.config = config;
  }

  @GET
  @Path("/liveness")
  public Response liveness() {
    if (hasFeatures()) {
      return Response.ok().build();
    }

    return Response.status(503).build();
  }

  @GET
  @Path("/readiness")
  public Response readiness() {
    if (hasFeatures()) {
      return Response.ok().build();
    }

    return Response.status(503).build();
  }

  // Stale still has its features (the connection may have stopped for good), so restarting would only lose them
  private boolean hasFeatures() {
    final Readiness readiness = config.getReadiness();
    return readiness == Readiness.Ready || readiness == Readiness.Stale;
  }
}
