package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT v.id FROM task_view v WHERE v.board_id = $1""")
public record View(UUID id) {}
