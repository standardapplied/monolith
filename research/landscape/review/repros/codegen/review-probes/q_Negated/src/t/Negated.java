package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM tasks t WHERE NOT (t.board_id = $1)""")
public record Negated(UUID id) {}
