package io.featurehub.client.usage;

import io.featurehub.client.InternalFeatureRepository;
import io.featurehub.client.RepositoryEventHandler;
import java.util.LinkedList;
import java.util.List;

public class UsageAdapter {
  private final List<UsagePlugin> plugins = new LinkedList<>();
  final InternalFeatureRepository repository;
  final RepositoryEventHandler usageHandlerSub;

  public UsageAdapter(InternalFeatureRepository repo) {
    this.repository = repo;
    usageHandlerSub = repo.registerUsageStream(this::process);
  }

  public void close() {
    usageHandlerSub.cancel();
  }

  public void process(UsageEvent event) {
    plugins.forEach((p) -> {
      if (p.shouldRunAsync()) {
        repository.execute(() -> p.send(event));
      } else {
        p.send(event);
      }
    });
  }

  /**
   * Stops listening to this adapter's repository, and gives its plugins to a new adapter listening to another.
   */
  public UsageAdapter moveTo(InternalFeatureRepository repo) {
    close();
    final UsageAdapter moved = new UsageAdapter(repo);
    moved.plugins.addAll(plugins);
    return moved;
  }

  public void registerPlugin(UsagePlugin plugin) {
    plugins.add(plugin);
  }
}
