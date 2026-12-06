package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM "Tasks" t WHERE t.board_id = $1""")
public record Quoted(UUID id) {}
