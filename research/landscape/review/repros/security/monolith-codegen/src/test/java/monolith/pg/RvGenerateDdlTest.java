package monolith.pg;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

class RvGenerateDdlTest {
  private static final String IMPORTS = "package t; import java.util.UUID; import monolith.pg.*; ";

  @Test
  void generate() throws Exception {
    Path out = Path.of(System.getProperty("rv.out"));
    Map<String, String> sources = Map.of(
        "t.Patient", IMPORTS + "@Audited @AccessControlled(read = {\"viewer\", \"care_team\"}, write = {\"owner\"}) @PgType"
            + " public record Patient(UUID id, @Tenant UUID org, String name, @Encrypted String ssn) {}",
        "t.Acct", IMPORTS + "@Audited @PgType public record Acct(UUID id, @Tenant String org, int balance) {}",
        "t.Note", IMPORTS + "@AccessControlled(read = {\"viewer\"}, write = {\"editor\"}) @PgType"
            + " public record Note(String id, @Tenant String org, String body) {}",
        "t.Doc", IMPORTS + "@AccessControlled(relationAgnostic = true) @PgType"
            + " public record Doc(UUID id, @Tenant String org, String body) {}");
    var compiler = ToolProvider.getSystemJavaCompiler();
    var fm = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
    Path work = Files.createTempDirectory("rv-proc");
    var units = new ArrayList<JavaFileObject>();
    sources.forEach((fqn, code) -> units.add(new SimpleJavaFileObject(
        URI.create("string:///" + fqn.replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE) {
      @Override public CharSequence getCharContent(boolean ignore) { return code; }
    }));
    compiler.getTask(null, fm, d -> {}, List.of("-proc:only", "-processor", "monolith.pg.PgTypeProcessor",
        "-s", Files.createDirectories(out.resolve("gen")).toString(),
        "-d", Files.createDirectories(work.resolve("classes")).toString(),
        "-Amonolith.sqlDir=" + out.resolve("sql")), null, units).call();
  }
}
