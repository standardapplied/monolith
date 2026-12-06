package rv;
import java.util.UUID; import java.math.BigDecimal; import java.time.*; import monolith.pg.*;
@PgQuery("SELECT id, title, done, assignee, qty FROM rv_tasks WHERE board_id = $1 ORDER BY title")
public record More(UUID id, String title) {}
