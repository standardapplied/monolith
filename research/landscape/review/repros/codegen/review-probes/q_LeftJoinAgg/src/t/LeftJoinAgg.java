package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT b.id, count(t.id) FROM boards b LEFT JOIN tasks t ON t.board_id = b.id AND t.done = false WHERE b.owner = $1 GROUP BY b.id""")
public record LeftJoinAgg(UUID id, long n) {}
