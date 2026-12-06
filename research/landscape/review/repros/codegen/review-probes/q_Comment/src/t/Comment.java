package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    -- tasks from one board
    SELECT t.id FROM tasks t WHERE board_id = $1""")
public record Comment(UUID id) {}
