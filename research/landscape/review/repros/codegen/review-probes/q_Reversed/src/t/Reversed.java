package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM tasks t WHERE $1 = t.board_id""")
public record Reversed(UUID id) {}
