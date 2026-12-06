package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id, b.name FROM tasks t JOIN boards b USING (board_id) WHERE t.assignee = $1""")
public record JoinUsing(UUID id, String name) {}
