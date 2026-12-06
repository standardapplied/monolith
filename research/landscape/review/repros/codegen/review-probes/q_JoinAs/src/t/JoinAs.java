package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id, b.name FROM tasks t JOIN boards AS b ON b.id = t.board_id WHERE t.assignee = $1""")
public record JoinAs(UUID id, String name) {}
