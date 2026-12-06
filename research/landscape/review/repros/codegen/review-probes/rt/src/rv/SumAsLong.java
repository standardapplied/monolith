package rv;
import java.util.UUID; import java.math.BigDecimal; import java.time.*; import monolith.pg.*;
@PgQuery("SELECT sum(big) FROM rv_tasks WHERE board_id = $1")
public record SumAsLong(long total) {}
