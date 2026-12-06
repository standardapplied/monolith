package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM tasks t WHERE t.assignee = $1 OR t.reporter = $1""")
public record OrTwice(UUID id) {}
