package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id, b.name FROM tasks t JOIN public.boards b ON b.id = t.board_id WHERE t.assignee = $1""")
public record JoinSchema(UUID id, String name) {}
