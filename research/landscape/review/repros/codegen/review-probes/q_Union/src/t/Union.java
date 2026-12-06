package t;
import java.util.UUID; import monolith.pg.*;
@PgQuery("""
    SELECT a.id FROM alpha a WHERE a.k = $1 UNION ALL SELECT b.id FROM beta b WHERE b.k = $1""")
public record Union(UUID id) {}
