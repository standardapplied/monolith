package rv;
import java.util.UUID; import java.math.BigDecimal; import java.time.*; import monolith.pg.*;
@PgType public record Nul(@PgNull UUID a, @PgNull String b, @PgNull byte[] c, @PgNull BigDecimal d, @PgNull Json e,
    @PgNull int[] f, @PgNull long[] g, @PgNull String[] h, @PgNull Integer i, @PgNull Long j, @PgNull Short k,
    @PgNull Boolean l, @PgNull Double m, @PgNull Float n, @PgNull LocalDate o, @PgNull LocalTime p,
    @PgNull LocalDateTime q, @PgNull Instant r, @PgNull OffsetDateTime s) {}
