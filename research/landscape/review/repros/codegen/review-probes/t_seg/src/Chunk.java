import monolith.pg.*;
@PgType public record Chunk(int seg, byte[] bytes) {}
