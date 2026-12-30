package todo.backend.resources;


import io.featurehub.client.Readiness;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;
import todo.backend.FeatureHub;

@Singleton
@Path("/health")
public class HealthResource {
  private final FeatureHub featureHub;

  @Inject
  public HealthResource(FeatureHub featureHub) {
    this.featureHub = featureHub;
  }

  @GET
  @Path("/disconnect")
  public Response disableEdge() {
    featureHub.getConfig().closeEdge();
    return Response.ok().build();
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
