package todo.backend.resources;


import io.featurehub.client.Readiness;
import javax.inject.Inject;
import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.core.Response;
import todo.backend.FeatureHub;

@Path("/health")
public class HealthResource {
  private final FeatureHub featureHub;

  @Inject
  public HealthResource(FeatureHub featureHub) {
    this.featureHub = featureHub;
  }

  @GET
  @Path(("/liveness"))
  public Response liveness() {
    if (hasFeatures()) {
      return Response.ok().build();
    }

    return Response.serverError().build();
  }

  @GET
  @Path(("/readiness"))
  public Response readiness() {
    if (hasFeatures()) {
      return Response.ok().build();
    }

    return Response.serverError().build();
  }

  // Stale still has its features (the connection may have stopped for good), so restarting would only lose them
  private boolean hasFeatures() {
    final Readiness readiness = featureHub.getConfig().getReadiness();
    return readiness == Readiness.Ready || readiness == Readiness.Stale;
  }
}
