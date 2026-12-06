package rv;
import java.util.UUID; import java.math.BigDecimal; import java.time.*; import monolith.pg.*;
@PgQuery("SELECT arr, arr2, num, tm, ts, d FROM rv_odd WHERE k = $1")
public record Odd(int[] arr, String[] arr2, BigDecimal num, LocalTime tm, Instant ts, LocalDate d) {}
