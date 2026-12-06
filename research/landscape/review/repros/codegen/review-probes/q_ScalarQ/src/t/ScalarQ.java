package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id, (SELECT count(*) FROM comments c WHERE c.task_id = t.id) AS n FROM tasks t WHERE t.board_id = $1""")
public record ScalarQ(UUID id, long n) {}
