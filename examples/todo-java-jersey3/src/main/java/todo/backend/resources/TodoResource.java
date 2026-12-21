package todo.backend.resources;

import com.segment.analytics.messages.IdentifyMessage;
import io.featurehub.client.ClientContext;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.WebApplicationException;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import todo.api.TodoService;
import todo.backend.FeatureHub;
import todo.backend.FeatureHubClientContextThreadLocal;
import todo.backend.TodoTitles;
import todo.model.Todo;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Singleton
public class TodoResource implements TodoService {
  private static final Logger log = LoggerFactory.getLogger(TodoResource.class);
  private final FeatureHub featureHub;
  Map<String, Map<String, Todo>> todos = new ConcurrentHashMap<>();

  @Inject
  public TodoResource(FeatureHub config) {
    this.featureHub = config;
    log.info("created");
  }

  private Map<String, Todo> getTodoMap(String user) {
    return todos.computeIfAbsent(user, (key) -> new ConcurrentHashMap<>());
  }

  // ideally we wouldn't do it this way, but this is the API, the user is in the url
  // rather than in the Authorisation token. If it was in the token we would do the context
  // creation in a filter and inject the context instead
  private List<Todo> getTodoList(Map<String, Todo> todos, String user) {
    ClientContext fhClient = fhClient(user);

    final List<Todo> todoList = todos.values().stream().map(t -> t.copy().title(processTitle(fhClient, t.getTitle()))).collect(Collectors.toList());
    return todoList;
  }

  // featurehub-sdk-docs todo-server-tests.yaml todo_api.title_processing
  private String processTitle(ClientContext fhClient, String title) {
    return TodoTitles.process(fhClient, title);
  }

  @NotNull private ClientContext fhClient(String user) {
    try {
      final ClientContext context = featureHub.getConfig().newContext()
        .userKey(user)
        .attrs("mine", List.of("yours", "his"))
        .build().get();

      FeatureHubClientContextThreadLocal.set(context);

      if (featureHub.segmentAnalytics() != null) {
        // this should have the current user's details augmented into it
        featureHub.segmentAnalytics().getAnalytics().enqueue(IdentifyMessage.builder().userId(user));
      }

      return context;
    } catch (Exception e) {
      log.error("Unable to get context!", e);
      throw new WebApplicationException(e);
    }
  }

  @Override
  public List<Todo> addTodo(@NotNull String user, Todo body) {
    if (body.getId() == null || body.getId().isEmpty()) {
      body.id(UUID.randomUUID().toString());
    }

    if (body.getResolved() == null) {
      body.resolved(false);
    }

    Map<String, Todo> userTodo = getTodoMap(user);
    userTodo.put(body.getId(), body);

    return getTodoList(userTodo, user);
  }

  @Override
  public List<Todo> listTodos(@NotNull String user) {
    return getTodoList(getTodoMap(user), user);
  }

  @Override
  public void removeAllTodos(@NotNull String user) {
    getTodoMap(user).clear();
  }

  @Override
  public List<Todo> removeTodo(@NotNull String user, @NotNull String id) {
    Map<String, Todo> userTodo = getTodoMap(user);
    userTodo.remove(id);
    return getTodoList(userTodo, user);
  }

  @Override
  public List<Todo> resolveTodo(@NotNull String id, @NotNull String user) {
    Map<String, Todo> userTodo = getTodoMap(user);

    Todo todo = userTodo.get(id);

    if (todo == null) {
      throw new NotFoundException();
    }

    todo.setResolved(true);

    return getTodoList(userTodo, user);
  }
}
