package rv;
import java.util.UUID; import java.math.BigDecimal; import java.time.*; import monolith.pg.*;
@PgQuery("SELECT big, created FROM rv_tasks WHERE board_id = $1 ORDER BY title")
public record Swap(Instant created, long big) {}
