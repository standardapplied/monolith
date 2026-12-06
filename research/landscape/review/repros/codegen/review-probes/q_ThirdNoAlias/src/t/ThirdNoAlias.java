package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT t.id FROM tasks t JOIN boards b ON b.id = t.board_id JOIN orgs ON orgs.id = b.org_id WHERE t.assignee = $1""")
public record ThirdNoAlias(UUID id) {}
