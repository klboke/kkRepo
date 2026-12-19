package com.github.klboke.kkrepo.persistence.jdbc.api;

import com.github.klboke.kkrepo.persistence.jdbc.api.model.ComponentRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Criteria of a Nexus-compatible component search page. Every present criterion must match; an
 * absent (null) one leaves the component unconstrained.
 *
 * <p>{@link #matches(ComponentRecord)} is the reference semantics: database implementations may
 * narrow candidates with indexes, but must return exactly the components it accepts, except for
 * the full-text tokenization differences described on {@link KeywordCriterion}.
 */
public record ComponentSearchFilter(
    TextCriterion namespace, TextCriterion name, TextCriterion version, KeywordCriterion keyword) {

  public static final ComponentSearchFilter NONE = new ComponentSearchFilter(null, null, null, null);

  /** Exact, case-sensitive coordinates; null values are unconstrained. */
  public static ComponentSearchFilter exact(String namespace, String name, String version) {
    return new ComponentSearchFilter(
        TextCriterion.exact(namespace), TextCriterion.exact(name), TextCriterion.exact(version), null);
  }

  public boolean matches(ComponentRecord component) {
    return (namespace == null || namespace.matches(component.namespace()))
        && (name == null || name.matches(component.name()))
        && (version == null || version.matches(component.version()))
        && (keyword == null || keyword.matches(component));
  }

  /** A case-sensitive value, matched whole or, with {@code prefix}, as a leading prefix. */
  public record TextCriterion(String value, boolean prefix) {
    public TextCriterion {
      java.util.Objects.requireNonNull(value, "value");
    }

    public static TextCriterion exact(String value) {
      return value == null ? null : new TextCriterion(value, false);
    }

    public boolean matches(String candidate) {
      return candidate != null && (prefix ? candidate.startsWith(value) : candidate.equals(value));
    }
  }

  /**
   * A Nexus {@code q} keyword, matched like the words of the Nexus {@code _all} field: every word
   * of the keyword must be a word of the component's search document (namespace, name, version,
   * kind, format and string attributes, as stored in {@code component_search}). Only a {@code *}
   * at the end of the keyword makes its last word a prefix. A word is a run of letters and digits,
   * compared lower-cased with {@link Locale#ROOT}, so {@code acme_widget}, {@code Acme.Widget} and
   * {@code acme-widget} all match a component named {@code acme-widget}, {@code tool} does not
   * match {@code toolbox} and {@code tool*} does. A raw component, whose name is its path, matches
   * any segment of that path.
   *
   * <p>Databases return the components {@link #matches} accepts, whatever the length of a word and
   * also for full-text stopwords, with two exceptions on MySQL, whose FULLTEXT parser keeps
   * underscores inside words and does not index words of more than 84 characters: a single word
   * does not find the end of {@code acme_widget} ({@code widget}), and a prefix does not find the
   * longer words it starts.
   */
  public record KeywordCriterion(String value) {
    public KeywordCriterion {
      java.util.Objects.requireNonNull(value, "value");
    }

    /** One required word; with {@code prefix}, any word starting with it. */
    public record Word(String text, boolean prefix) {
      boolean matches(String candidate) {
        return prefix ? candidate.startsWith(text) : candidate.equals(text);
      }
    }

    /** The lower-cased words of the keyword; a keyword without any word matches nothing. */
    public List<Word> words() {
      List<String> texts = words(value);
      boolean prefix = value.length() > 1 && value.endsWith("*")
          && Character.isLetterOrDigit(value.codePointBefore(value.length() - 1));
      List<Word> words = new ArrayList<>(texts.size());
      for (int index = 0; index < texts.size(); index++) {
        words.add(new Word(texts.get(index), prefix && index == texts.size() - 1));
      }
      return words;
    }

    public boolean matches(ComponentRecord component) {
      List<Word> required = words();
      if (required.isEmpty()) {
        return false;
      }
      List<String> document = new ArrayList<>();
      document.addAll(words(component.namespace()));
      document.addAll(words(component.name()));
      document.addAll(words(component.version()));
      document.addAll(words(component.kind()));
      document.addAll(words(component.format() == null ? null : component.format().name()));
      if (component.attributes() != null) {
        component.attributes().forEach((key, attribute) -> {
          document.addAll(words(key));
          if (attribute instanceof String text) {
            document.addAll(words(text));
          }
        });
      }
      return required.stream().allMatch(word -> document.stream().anyMatch(word::matches));
    }

    private static List<String> words(String text) {
      if (text == null || text.isEmpty()) {
        return List.of();
      }
      List<String> words = new ArrayList<>();
      StringBuilder word = new StringBuilder();
      text.codePoints().forEach(codePoint -> {
        if (Character.isLetterOrDigit(codePoint)) {
          word.appendCodePoint(codePoint);
        } else if (!word.isEmpty()) {
          words.add(word.toString().toLowerCase(Locale.ROOT));
          word.setLength(0);
        }
      });
      if (!word.isEmpty()) {
        words.add(word.toString().toLowerCase(Locale.ROOT));
      }
      return words;
    }
  }
}
