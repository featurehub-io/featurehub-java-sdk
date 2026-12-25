package todo.backend.resources;

import io.featurehub.client.snapshot.SnapshotHandler;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import todo.backend.FeatureHub;

/**
 * GET /features: the features for the context in the query string, as a snapshot (featurehub-sdk-docs
 * feature-snapshot-protocol.yaml), so clients can read them from the todo server instead of FeatureHub.
 */
@Singleton
@Path("/features")
public class FeaturesResource {
  private final FeatureHub featureHub;

  @Inject
  public FeaturesResource(FeatureHub featureHub) {
    this.featureHub = featureHub;
  }

  @GET
  public Response features(@Context UriInfo uri, @HeaderParam("If-None-Match") String ifNoneMatch) {
    final SnapshotHandler handler = featureHub.snapshotHandler();

    if (handler == null) {
      return Response.status(Response.Status.NOT_FOUND).build();
    }

    final SnapshotHandler.Response answer = handler.handle(uri.getRequestUri().getRawQuery(), ifNoneMatch);
    final Response.ResponseBuilder response = Response.status(answer.getStatus()).entity(answer.getBody());
    answer.getHeaders().forEach(response::header);
    return response.build();
  }

  // the CORS preflight browsers send, as If-None-Match is not a safelisted header
  @OPTIONS
  public Response preflight() {
    final Response.ResponseBuilder response = Response.noContent();
    SnapshotHandler.corsHeaders().forEach(response::header);
    return response.build();
  }
}
