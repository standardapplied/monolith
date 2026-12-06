package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM tasks t WHERE t.title <> 'no limit' AND t.board_id = $1""")
public record Literal(UUID id) {}
