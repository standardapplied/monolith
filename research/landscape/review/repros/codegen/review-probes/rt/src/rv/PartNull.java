package rv;
import java.util.UUID; import java.math.BigDecimal; import java.time.*; import monolith.pg.*;
@PgQuery("SELECT id, note, qty FROM rv_tasks WHERE board_id = $1 ORDER BY title")
public record PartNull(UUID id, @PgNull String note, int qty) {}
