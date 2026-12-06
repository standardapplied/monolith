package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM tasks, boards WHERE owner = $1 AND boards.id = tasks.board_id""")
public record Comma(UUID id) {}
