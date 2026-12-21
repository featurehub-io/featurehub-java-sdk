package io.featurehub.client;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.function.Consumer;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs tasks one at a time, in the order they were added, on an executor that may have several threads: a store must
 * be told of a deletion after the set of features before it, and a listener of each readiness in turn.
 */
class OrderedTasks {
  private static final Logger log = LoggerFactory.getLogger(OrderedTasks.class);
  private final Consumer<Runnable> executor;
  // guarded by itself, as is running
  private final Queue<Runnable> tasks = new ArrayDeque<>();
  private boolean running;

  OrderedTasks(@NotNull Consumer<Runnable> executor) {
    this.executor = executor;
  }

  /** Adds a task without starting it, so it can be called holding the lock that decides the order. */
  void add(@NotNull Runnable task) {
    synchronized (tasks) {
      tasks.add(task);
    }
  }

  /** Starts running the tasks, unless they already are. Don't hold a lock: the executor may run them here. */
  void start() {
    synchronized (tasks) {
      if (running || tasks.isEmpty()) {
        return;
      }

      running = true;
    }

    try {
      executor.accept(this::drain);
    } catch (RuntimeException e) {
      synchronized (tasks) {
        running = false;
      }

      throw e;
    }
  }

  private void drain() {
    while (true) {
      final Runnable task;

      synchronized (tasks) {
        task = tasks.poll();

        if (task == null) {
          running = false;
          return;
        }
      }

      try {
        task.run();
      } catch (Throwable e) {
        // the ones after it are still wanted
        log.error("[featurehub-sdk] a listener failed", e);
      }
    }
  }
}
