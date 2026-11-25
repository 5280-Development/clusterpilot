package io.github.fifty280.cluster.pilot.resource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.fifty280.cluster.pilot.resource.LabelSelectorMatcher.SelectorParseException;
import io.fabric8.kubernetes.api.model.LabelSelectorBuilder;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Phase-6 Task 1 — the {@code ?selector=} grammar for the table endpoint:
 * the same label-selector syntax kubectl accepts on {@code --selector}
 * ({@code k}, {@code !k}, {@code k=v}/{@code k==v}/{@code k!=v},
 * {@code k in (a,b)}, {@code k notin (a,b)}, comma-ANDed), with
 * Kubernetes null-label semantics and {@link SelectorParseException} on
 * malformed input (mapped to HTTP 400 at the controller).
 */
class LabelSelectorMatcherTest {

  private static final Map<String, String> WEB = Map.of("app", "web", "tier", "frontend");
  private static final Map<String, String> DB = Map.of("app", "db", "tier", "backend");
  private static final Map<String, String> NONE = Map.of();

  // ---------------------------------------------------------- equality

  @Test
  void equality_single_equals() {
    LabelSelectorMatcher m = LabelSelectorMatcher.parse("app=web");
    assertThat(m.matches(WEB)).isTrue();
    assertThat(m.matches(DB)).isFalse();
  }

  @Test
  void equality_double_equals() {
    LabelSelectorMatcher m = LabelSelectorMatcher.parse("app==web");
    assertThat(m.matches(WEB)).isTrue();
    assertThat(m.matches(DB)).isFalse();
  }

  @Test
  void inequality() {
    LabelSelectorMatcher m = LabelSelectorMatcher.parse("app!=web");
    assertThat(m.matches(WEB)).isFalse();
    assertThat(m.matches(DB)).isTrue();
  }

  // ---------------------------------------------------------- set-based

  @Test
  void in_set() {
    LabelSelectorMatcher m = LabelSelectorMatcher.parse("app in (web,db)");
    assertThat(m.matches(WEB)).isTrue();
    assertThat(m.matches(DB)).isTrue();
    assertThat(m.matches(Map.of("app", "cache"))).isFalse();
  }

  @Test
  void in_set_single_value() {
    LabelSelectorMatcher m = LabelSelectorMatcher.parse("app in (web)");
    assertThat(m.matches(WEB)).isTrue();
    assertThat(m.matches(DB)).isFalse();
  }

  @Test
  void notin_set() {
    LabelSelectorMatcher m = LabelSelectorMatcher.parse("app notin (web,db)");
    assertThat(m.matches(WEB)).isFalse();
    assertThat(m.matches(DB)).isFalse();
    assertThat(m.matches(Map.of("app", "cache"))).isTrue();
  }

  // ---------------------------------------------------------- existence

  @Test
  void bare_key_exists() {
    LabelSelectorMatcher m = LabelSelectorMatcher.parse("app");
    assertThat(m.matches(WEB)).isTrue();
    assertThat(m.matches(Map.of("other", "x"))).isFalse();
  }

  @Test
  void bang_key_absent() {
    LabelSelectorMatcher m = LabelSelectorMatcher.parse("!app");
    assertThat(m.matches(WEB)).isFalse();
    assertThat(m.matches(Map.of("other", "x"))).isTrue();
  }

  // ---------------------------------------------------------- comma AND

  @Test
  void comma_ands_requirements() {
    LabelSelectorMatcher m = LabelSelectorMatcher.parse("app=web,tier=frontend");
    assertThat(m.matches(WEB)).isTrue();
    assertThat(m.matches(Map.of("app", "web"))).isFalse();
    assertThat(m.matches(DB)).isFalse();
  }

  @Test
  void comma_and_with_set_and_bang() {
    LabelSelectorMatcher m = LabelSelectorMatcher.parse("tier in (frontend,edge),!internal");
    assertThat(m.matches(WEB)).isTrue();
    assertThat(m.matches(Map.of("tier", "frontend", "internal", "y"))).isFalse();
    assertThat(m.matches(DB)).isFalse();
  }

  // ---------------------------------------------------------- null labels

  @Test
  void null_and_empty_labels_semantics() {
    // Kubernetes semantics: != and !k match objects WITHOUT the label;
    // = never matches an absent label.
    assertThat(LabelSelectorMatcher.parse("app!=web").matches(null)).isTrue();
    assertThat(LabelSelectorMatcher.parse("app!=web").matches(NONE)).isTrue();
    assertThat(LabelSelectorMatcher.parse("!app").matches(null)).isTrue();
    assertThat(LabelSelectorMatcher.parse("!app").matches(NONE)).isTrue();
    assertThat(LabelSelectorMatcher.parse("app=web").matches(null)).isFalse();
    assertThat(LabelSelectorMatcher.parse("app=web").matches(NONE)).isFalse();
    assertThat(LabelSelectorMatcher.parse("app").matches(null)).isFalse();
    assertThat(LabelSelectorMatcher.parse("app in (web,db)").matches(null)).isFalse();
    assertThat(LabelSelectorMatcher.parse("app notin (web,db)").matches(null)).isTrue();
  }

  @Test
  void empty_selector_matches_everything() {
    assertThat(LabelSelectorMatcher.parse(null).matches(WEB)).isTrue();
    assertThat(LabelSelectorMatcher.parse(null).matches(null)).isTrue();
    assertThat(LabelSelectorMatcher.parse("").matches(WEB)).isTrue();
    assertThat(LabelSelectorMatcher.parse("   ").matches(WEB)).isTrue();
  }

  // ---------------------------------------------------------- malformed → 400

  @Test
  void malformed_input_throws_selector_parse_exception() {
    for (String bad :
        new String[] {
          "=x",             // leading operator, no key
          "k in (",         // unterminated value list
          "k v",            // bare space-separated junk
          "k in a,b",       // unparenthesized set
          "k in (a,b",      // missing close paren
          "k=",             // empty value
          "k==",            // empty value after ==
          "!",              // bang without key
          "k!=",            // empty value after !=
          "k,",             // trailing empty requirement
          "k in ()",        // empty value in set
          "k=va lue"        // space inside value
        }) {
      assertThatThrownBy(() -> LabelSelectorMatcher.parse(bad))
          .as("selector %s is malformed", bad)
          .isInstanceOf(SelectorParseException.class)
          .isInstanceOf(IllegalArgumentException.class);
    }
  }

  // ---------------------------------------------------------- print

  @Test
  void print_round_trips_match_labels_and_expressions() {
    var sel =
        new LabelSelectorBuilder()
            .withMatchLabels(Map.of("app", "web"))
            .addNewMatchExpression()
            .withKey("tier")
            .withOperator("In")
            .withValues("frontend", "edge")
            .endMatchExpression()
            .addNewMatchExpression()
            .withKey("internal")
            .withOperator("DoesNotExist")
            .endMatchExpression()
            .addNewMatchExpression()
            .withKey("version")
            .withOperator("Exists")
            .endMatchExpression()
            .build();

    String printed = LabelSelectorMatcher.print(sel);
    LabelSelectorMatcher m = LabelSelectorMatcher.parse(printed);

    assertThat(m.matches(Map.of("app", "web", "tier", "frontend", "version", "2")))
        .as("printed selector %s re-parses and matches", printed)
        .isTrue();
    assertThat(m.matches(Map.of("app", "web", "tier", "frontend", "version", "2", "internal", "y")))
        .isFalse();
  }

  @Test
  void print_null_is_empty() {
    assertThat(LabelSelectorMatcher.print(null)).isEmpty();
  }

  @Test
  void print_skips_requirements_with_null_operator() {
    // a matchExpression without an operator has no selector syntax — print
    // must skip it, never NPE on the switch
    var sel =
        new LabelSelectorBuilder()
            .withMatchLabels(Map.of("app", "web"))
            .addNewMatchExpression()
            .withKey("orphan")
            .endMatchExpression()
            .build();

    assertThat(LabelSelectorMatcher.print(sel)).isEqualTo("app=web");
  }
}
