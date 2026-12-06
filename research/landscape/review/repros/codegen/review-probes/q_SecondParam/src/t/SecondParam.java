package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM tasks t WHERE t.status = $2 AND t.board_id = ANY($1)""")
public record SecondParam(UUID id) {}
