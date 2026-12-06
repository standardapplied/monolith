package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM public.tasks t WHERE t.board_id = $1""")
public record SchemaBase(UUID id) {}
