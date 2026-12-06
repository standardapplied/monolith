package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM tasks t WHERE t.board_id IN (SELECT id FROM boards WHERE owner = $1)""")
public record SubIn(UUID id) {}
