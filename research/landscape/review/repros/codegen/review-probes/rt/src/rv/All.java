package rv;
import java.util.UUID; import java.math.BigDecimal; import java.time.*; import monolith.pg.*;
@PgType public record All(UUID a, String b, byte[] c, BigDecimal d, Json e, int[] f, long[] g, String[] h,
    int i, long j, short k, boolean l, double m, float n,
    LocalDate o, LocalTime p, LocalDateTime q, Instant r, OffsetDateTime s) {}
