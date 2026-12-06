package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id, u.name FROM tasks t JOIN users u ON lower(u.email) = t.assignee WHERE t.board_id = $1""")
public record JoinFn(UUID id, String name) {}
