package monolith.pg;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.Diagnostic;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

/** Review repros: SQL shapes for which the regex-derived rule is silently wrong or partial. */
class InvalidationParseReproTest {

  private record Out(boolean hasErrors, String rule) {}

  private static Out rule(String sql) throws Exception {
    var compiler = ToolProvider.getSystemJavaCompiler();
    var diagnostics = new javax.tools.DiagnosticCollector<JavaFileObject>();
    var fm = compiler.getStandardFileManager(diagnostics, null, StandardCharsets.UTF_8);
    Path work = Files.createTempDirectory("rv-proc");
    Path gen = Files.createDirectories(work.resolve("gen"));
    String code = "package t; import java.util.UUID; import monolith.pg.*; @PgQuery(\"" + sql
        + "\") public record Q(UUID id) {}";
    JavaFileObject unit = new SimpleJavaFileObject(URI.create("string:///t/Q.java"), JavaFileObject.Kind.SOURCE) {
      @Override public CharSequence getCharContent(boolean ignore) { return code; }
    };
    compiler.getTask(null, fm, diagnostics, new ArrayList<>(List.of("-proc:only", "-processor",
        "monolith.pg.PgTypeProcessor", "-s", gen.toString(), "-d", work.toString())), null, List.of(unit)).call();
    boolean processorError = diagnostics.getDiagnostics().stream()
        .filter(d -> d.getKind() == Diagnostic.Kind.ERROR).map(d -> d.getMessage(null))
        .anyMatch(m -> !m.contains("does not exist") && !m.contains("cannot find symbol"));
    Path file = gen.resolve("t/QInvalidation.java");
    String body = Files.exists(file) ? Files.readString(file) : "<no rule generated>";
    int at = body.indexOf("switch");
    return new Out(processorError, at < 0 ? body : body.substring(at, body.indexOf("default:")).replaceAll("\\s+", " "));
  }

  private static void expectCase(String sql, String table) throws Exception {
    Out out = rule(sql);
    assertTrue(out.hasErrors() || out.rule().contains("case \"" + table + "\""),
        "no compile error, yet a change to '" + table + "' wakes nobody. SQL: " + sql + " => rule: " + out.rule());
  }

  @Test void mixedCaseTableName() throws Exception {
    expectCase("SELECT id FROM Tasks WHERE board_id = $1", "tasks");
  }

  @Test void schemaQualifiedTable() throws Exception {
    expectCase("SELECT id FROM public.tasks t WHERE t.board_id = $1", "tasks");
  }

  @Test void joinWithAsAlias() throws Exception {
    expectCase("SELECT w.id, b.name FROM widgets w JOIN boxes AS b ON b.id = w.box_id WHERE w.owner = $1", "boxes");
  }

  @Test void joinUsing() throws Exception {
    expectCase("SELECT w.id, b.name FROM widgets w JOIN boxes b USING (box_id) WHERE w.owner = $1", "boxes");
  }

  @Test void joinWithoutAlias() throws Exception {
    expectCase("SELECT widgets.id, boxes.name FROM widgets JOIN boxes ON boxes.id = widgets.box_id WHERE widgets.owner = $1", "boxes");
  }

  @Test void subqueryInWhere() throws Exception {
    expectCase("SELECT t.id FROM tasks t WHERE t.board_id = $1 AND EXISTS (SELECT 1 FROM members m WHERE m.board_id = t.board_id)", "members");
  }

  @Test void subqueryInSelectList() throws Exception {
    expectCase("SELECT t.id, (SELECT count(*) FROM comments c WHERE c.task_id = t.id) FROM tasks t WHERE t.board_id = $1", "tasks");
  }

  @Test void cte() throws Exception {
    expectCase("WITH open AS (SELECT * FROM tasks WHERE NOT done) SELECT o.id FROM open o WHERE o.board_id = $1", "tasks");
  }

  @Test void disjunctionMakesTheParamColumnInsufficient() throws Exception {
    Out out = rule("SELECT t.id FROM tasks t WHERE t.board_id = $1 OR t.pinned");
    assertTrue(out.hasErrors() || !out.rule().contains("valuesOf.apply(\"board_id\")"),
        "a pinned task changing affects every param, but the rule wakes only its own board_id: " + out.rule());
  }

  @Test void secondJoinConditionIsDropped() throws Exception {
    Out out = rule("SELECT w.id FROM widgets w JOIN boxes b ON b.id = w.box_id AND b.tenant = w.tenant WHERE b.region = $1");
    assertTrue(out.hasErrors() || out.rule().contains("tenant"),
        "the back-reference lookup ignores the second join condition: " + out.rule());
  }
}
