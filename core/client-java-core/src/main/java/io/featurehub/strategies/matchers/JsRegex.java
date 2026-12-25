package io.featurehub.strategies.matchers;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * rollout-strategies.yaml matchers.regex: a strategy's pattern is JavaScript's, with no flags, and this writes it for
 * Java's engine, which reads many things differently (matchers.regex_vectors). For example [^] is any character and []
 * none; \s and \S are JavaScript's white space; . excludes only \n, \r, \u2028 and \u2029; \b is ASCII; $ is the end of
 * the text only; an escaped letter that means nothing in JavaScript (\Z, \a, \h, \Q, \p) is the letter; a { that starts
 * no quantifier is itself; in a class, a hyphen next to a class escape is itself, and [ and && are themselves. What
 * JavaScript rejects (a possessive quantifier, inline flags, an atomic group, a range out of order, an unclosed group)
 * gives null, and never matches.
 *
 * <p>A known difference, documented as matchers.regex allows: Java reads a character outside the Basic Multilingual
 * Plane (an emoji) as one, where JavaScript reads its two UTF-16 units, so ^.$ matches one emoji here and ^..$ does not.
 */
final class JsRegex {
  private JsRegex() {}

  // JavaScript's white space and line terminators, written for use inside a Java class
  static final String SPACES =
    "\\t\\n\\x0B\\f\\r \\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff";
  private static final String WORD = "A-Za-z0-9_";
  private static final String BOUNDARY =
    "(?:(?<=[" + WORD + "])(?![" + WORD + "])|(?<![" + WORD + "])(?=[" + WORD + "]))";
  private static final String NOT_BOUNDARY =
    "(?:(?<=[" + WORD + "])(?=[" + WORD + "])|(?<![" + WORD + "])(?![" + WORD + "]))";
  private static final String ANY_BUT_LINE_END = "[^\\n\\r\\u2028\\u2029]";

  private static final class Invalid extends RuntimeException {
    Invalid() {
      super(null, null, false, false);
    }
  }

  /** @return the pattern for Java, or null if JavaScript rejects it */
  static @Nullable String toJava(@NotNull String pattern) {
    try {
      return new Translator(pattern).translate();
    } catch (Invalid e) {
      return null;
    }
  }

  private enum Group { PLAIN, LOOKAHEAD, LOOKBEHIND }

  private static final class Translator {
    private final String p;
    private final StringBuilder out = new StringBuilder();
    private final int captures;
    private final boolean named;
    private int i;
    // the last thing written can take a quantifier
    private boolean quantifiable;
    // the last thing written was a quantifier, and whether it has been made lazy
    private boolean afterQuantifier;
    private boolean lazy;

    Translator(String p) {
      this.p = p;
      int count = 0;
      boolean hasNames = false;
      boolean inClass = false;

      for (int k = 0; k < p.length(); k++) {
        final char c = p.charAt(k);

        if (c == '\\') {
          k++;
        } else if (inClass) {
          inClass = c != ']';
        } else if (c == '[') {
          inClass = true;
        } else if (c == '(') {
          if (!p.startsWith("(?", k)) {
            count++;
          } else if (p.startsWith("(?<", k) && !p.startsWith("(?<=", k) && !p.startsWith("(?<!", k)) {
            count++;
            hasNames = true;
          }
        }
      }

      this.captures = count;
      this.named = hasNames;
    }

    String translate() {
      final Deque<Group> groups = new ArrayDeque<>();

      while (i < p.length()) {
        final char c = p.charAt(i);

        switch (c) {
          case '*':
          case '+':
          case '?':
            quantifier(String.valueOf(c));
            i++;
            continue;
          case '{': {
            final int end = quantifierEnd();

            if (end > 0) {
              quantifier(p.substring(i, end));
              i = end;
              continue;
            }

            atom("\\{");
            i++;
            continue;
          }
          case '\\':
            escape();
            continue;
          case '[':
            characterClass();
            continue;
          case '(':
            groups.push(openGroup());
            continue;
          case ')':
            if (groups.isEmpty()) {
              throw new Invalid();
            }

            out.append(')');
            i++;
            // a lookahead may take a quantifier (Annex B), a lookbehind may not
            mark(groups.pop() != Group.LOOKBEHIND);
            continue;
          case '.':
            atom(ANY_BUT_LINE_END);
            i++;
            continue;
          case '$':
            out.append("\\z");
            i++;
            mark(false);
            continue;
          case '^':
          case '|':
            out.append(c);
            i++;
            mark(false);
            continue;
          default:
            atom(literal(c));
            i++;
        }
      }

      if (!groups.isEmpty()) {
        throw new Invalid();
      }

      return out.toString();
    }

    private void mark(boolean canQuantify) {
      quantifiable = canQuantify;
      afterQuantifier = false;
    }

    private void atom(String java) {
      out.append(java);
      mark(true);
    }

    private void quantifier(String q) {
      if (afterQuantifier) {
        // only one ? after a quantifier, which makes it lazy: a++, a*+, a{2}+ and a+?? are errors in JavaScript
        if (!q.equals("?") || lazy) {
          throw new Invalid();
        }

        out.append('?');
        lazy = true;
        return;
      }

      if (!quantifiable) {
        throw new Invalid(); // nothing to repeat
      }

      out.append(q);
      quantifiable = false;
      afterQuantifier = true;
      lazy = false;
    }

    // the end of {n}, {n,} or {n,m} starting at i, or -1 if there is none there: then { is itself
    private int quantifierEnd() {
      int k = i + 1;
      final int start = k;

      while (k < p.length() && Character.isDigit(p.charAt(k))) {
        k++;
      }

      if (k == start || k >= p.length()) {
        return -1;
      }

      final String min = p.substring(start, k);
      String max = min;

      if (p.charAt(k) == ',') {
        final int maxStart = ++k;

        while (k < p.length() && Character.isDigit(p.charAt(k))) {
          k++;
        }

        max = k == maxStart ? null : p.substring(maxStart, k);
      }

      if (k >= p.length() || p.charAt(k) != '}') {
        return -1;
      }

      if (max != null && new java.math.BigInteger(min).compareTo(new java.math.BigInteger(max)) > 0) {
        throw new Invalid(); // numbers out of order
      }

      return k + 1;
    }

    private Group openGroup() {
      if (!p.startsWith("(?", i)) {
        out.append('(');
        i++;
        mark(false);
        return Group.PLAIN;
      }

      final Group group;
      final int length;

      if (p.startsWith("(?:", i)) {
        group = Group.PLAIN;
        length = 3;
      } else if (p.startsWith("(?=", i) || p.startsWith("(?!", i)) {
        group = Group.LOOKAHEAD;
        length = 3;
      } else if (p.startsWith("(?<=", i) || p.startsWith("(?<!", i)) {
        group = Group.LOOKBEHIND;
        length = 4;
      } else if (p.startsWith("(?<", i)) {
        final int close = p.indexOf('>', i + 3);

        if (close < 0 || !validName(p.substring(i + 3, close))) {
          throw new Invalid();
        }

        group = Group.PLAIN;
        length = close + 1 - i;
      } else {
        throw new Invalid(); // inline flags, atomic groups and the like
      }

      out.append(p, i, i + length);
      i += length;
      mark(false);
      return group;
    }

    private boolean validName(String name) {
      if (name.isEmpty() || !Character.isLetter(name.charAt(0))) {
        return false;
      }

      return name.chars().allMatch(Character::isLetterOrDigit);
    }

    // an escape outside a class, starting at the backslash
    private void escape() {
      if (i + 1 >= p.length()) {
        throw new Invalid(); // \ at end of pattern
      }

      final char e = p.charAt(i + 1);
      i += 2;

      switch (e) {
        case 'd': case 'D': case 'w': case 'W':
          atom("\\" + e);
          return;
        case 's':
          atom("[" + SPACES + "]");
          return;
        case 'S':
          atom("[^" + SPACES + "]");
          return;
        case 'b':
          out.append(BOUNDARY);
          mark(false);
          return;
        case 'B':
          out.append(NOT_BOUNDARY);
          mark(false);
          return;
        case 'k':
          if (named) {
            final int close = p.indexOf('>', i);

            if (!p.startsWith("<", i) || close < 0) {
              throw new Invalid();
            }

            atom("\\k" + p.substring(i, close + 1));
            i = close + 1;
          } else {
            atom("k");
          }
          return;
        default:
          if (e >= '1' && e <= '9') {
            backreference(e);
            return;
          }

          atom(literal(character(e)));
      }
    }

    // \1 to \9 and on: a backreference if there are that many groups, otherwise an octal escape or the digits
    private void backreference(char first) {
      int k = i;

      while (k < p.length() && Character.isDigit(p.charAt(k))) {
        k++;
      }

      final String digits = first + p.substring(i, k);
      final int number = Integer.parseInt(digits.length() > 9 ? digits.substring(0, 9) : digits);

      if (number <= captures) {
        i = k;
        // in a group, so a digit after it isn't read as part of the number, and a quantifier applies to it
        atom("(?:\\" + number + ")");
        return;
      }

      i--;
      atom(literal(character(p.charAt(i++))));
    }

    /**
     * The character an escape (whose letter is at i - 1) stands for, reading what follows it from i. Used in and out of
     * classes, for every escape that is one character.
     */
    private char character(char e) {
      switch (e) {
        case 'n': return '\n';
        case 'r': return '\r';
        case 't': return '\t';
        case 'f': return '\f';
        case 'v': return '\u000b';
        case '0':
          if (i < p.length() && isOctal(p.charAt(i))) {
            return octal('0');
          }
          return '\0';
        case 'c':
          if (i < p.length() && Character.isLetter(p.charAt(i)) && p.charAt(i) < 128) {
            return (char) (p.charAt(i++) % 32);
          }
          // \c without a letter is a backslash and a c: the c is read next
          i--;
          return '\\';
        case 'x':
          if (hex(2)) {
            final char x = (char) Integer.parseInt(p.substring(i, i + 2), 16);
            i += 2;
            return x;
          }
          return 'x';
        case 'u':
          if (hex(4)) {
            final char u = (char) Integer.parseInt(p.substring(i, i + 4), 16);
            i += 4;
            return u;
          }
          return 'u';
        default:
          if (isOctal(e)) {
            return octal(e);
          }
          // an identity escape: \Z, \a, \h, \_, \. and the like are the character itself
          return e;
      }
    }

    private boolean isOctal(char c) {
      return c >= '0' && c <= '7';
    }

    // a legacy octal escape (Annex B): up to three digits, at most \377
    private char octal(char first) {
      int value = first - '0';
      int read = 1;

      while (i < p.length() && read < 3 && isOctal(p.charAt(i)) && value * 8 + (p.charAt(i) - '0') <= 0377) {
        value = value * 8 + (p.charAt(i++) - '0');
        read++;
      }

      return (char) value;
    }

    private boolean hex(int count) {
      if (i + count > p.length()) {
        return false;
      }

      for (int k = i; k < i + count; k++) {
        if (Character.digit(p.charAt(k), 16) < 0) {
          return false;
        }
      }

      return true;
    }

    // one character, outside a class
    private String literal(char c) {
      if (Character.isLetterOrDigit(c) && c < 128) {
        return String.valueOf(c);
      }

      return String.format("\\u%04x", (int) c);
    }

    // a class item: a character, a range or a class escape
    private final class Item {
      final char from;
      final char to;
      final char classEscape; // d, D, w, W, s or S; 0 otherwise

      Item(char from, char to, char classEscape) {
        this.from = from;
        this.to = to;
        this.classEscape = classEscape;
      }
    }

    private Item classAtom() {
      if (i >= p.length()) {
        throw new Invalid(); // unterminated class
      }

      final char c = p.charAt(i++);

      if (c != '\\') {
        return new Item(c, c, (char) 0);
      }

      if (i >= p.length()) {
        throw new Invalid();
      }

      final char e = p.charAt(i++);

      switch (e) {
        case 'd': case 'D': case 'w': case 'W': case 's': case 'S':
          return new Item((char) 0, (char) 0, e);
        case 'b':
          return new Item('\b', '\b', (char) 0);
        case '-':
          return new Item('-', '-', (char) 0);
        default: {
          final char ch = character(e);
          return new Item(ch, ch, (char) 0);
        }
      }
    }

    private void characterClass() {
      i++;
      final boolean negated = i < p.length() && p.charAt(i) == '^';

      if (negated) {
        i++;
      }

      final List<Item> items = new ArrayList<>();

      while (true) {
        if (i >= p.length()) {
          throw new Invalid();
        }

        if (p.charAt(i) == ']') {
          i++;
          break;
        }

        final Item first = classAtom();

        if (i + 1 < p.length() && p.charAt(i) == '-' && p.charAt(i + 1) != ']') {
          i++;
          final Item second = classAtom();

          if (first.classEscape != 0 || second.classEscape != 0) {
            // a hyphen next to a class escape is itself (Annex B), and makes no range
            items.add(first);
            items.add(new Item('-', '-', (char) 0));
            items.add(second);
          } else if (first.from > second.from) {
            throw new Invalid(); // range out of order
          } else {
            items.add(new Item(first.from, second.from, (char) 0));
          }
        } else {
          items.add(first);
        }
      }

      if (items.isEmpty()) {
        // [] is no character, [^] any
        atom(negated ? "[\\s\\S]" : "(?!)");
        return;
      }

      final StringBuilder plain = new StringBuilder();
      final List<String> complements = new ArrayList<>();

      for (Item item : items) {
        switch (item.classEscape) {
          case 'd': plain.append("0-9"); break;
          case 'w': plain.append(WORD); break;
          case 's': plain.append(SPACES); break;
          case 'D': complements.add("0-9"); break;
          case 'W': complements.add(WORD); break;
          case 'S': complements.add(SPACES); break;
          default:
            plain.append(classChar(item.from));

            if (item.to != item.from) {
              plain.append('-').append(classChar(item.to));
            }
        }
      }

      final StringBuilder java = new StringBuilder("[");

      if (!negated) {
        // the characters, and everything outside each complement: a union of nested classes
        java.append(plain);
        complements.forEach(c -> java.append("[^").append(c).append(']'));
      } else if (complements.isEmpty()) {
        java.append('^').append(plain);
      } else {
        // not (plain or not c1 or not c2) = c1 and c2 and not plain: Java negates a nested class unreliably, so this
        // is written as an intersection
        java.append(complements.get(0));

        for (int k = 1; k < complements.size(); k++) {
          java.append("&&[").append(complements.get(k)).append(']');
        }

        if (plain.length() > 0) {
          java.append("&&[^").append(plain).append(']');
        }
      }

      atom(java.append(']').toString());
    }

    private String classChar(char c) {
      if (Character.isLetterOrDigit(c) && c < 128) {
        return String.valueOf(c);
      }

      return String.format("\\u%04x", (int) c);
    }
  }
}
