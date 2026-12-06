package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    WITH recent AS (SELECT e.user_id FROM events e WHERE e.kind = $2) SELECT u.id FROM users u JOIN recent r ON r.user_id = u.id WHERE org_id = $1""")
public record Cte(UUID id) {}
