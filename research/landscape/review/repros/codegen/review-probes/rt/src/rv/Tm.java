package rv;
import java.time.*; import monolith.pg.*;
@PgType public record Tm(Instant r, LocalDate o) {}
