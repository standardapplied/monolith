package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.board_id FROM tasks t GROUP BY t.board_id HAVING t.board_id = $1""")
public record Having(UUID id) {}
