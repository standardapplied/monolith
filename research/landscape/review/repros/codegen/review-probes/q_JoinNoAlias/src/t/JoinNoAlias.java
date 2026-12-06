package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT tasks.id, boards.name FROM tasks JOIN boards ON boards.id = tasks.board_id WHERE owner = $1""")
public record JoinNoAlias(UUID id, String name) {}
