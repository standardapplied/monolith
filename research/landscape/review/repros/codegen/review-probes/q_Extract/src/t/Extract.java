package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id, EXTRACT(epoch FROM t.created_at) AS age FROM tasks t WHERE board_id = $1""")
public record Extract(UUID id, double age) {}
