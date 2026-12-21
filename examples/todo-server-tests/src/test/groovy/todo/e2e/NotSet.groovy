package todo.e2e

/** A feature with no value: set with updateValue true and no value. */
final class NotSet {
  static final NotSet NOT_SET = new NotSet()

  private NotSet() {
  }

  String toString() { 'not set' }
}
