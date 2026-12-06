import monolith.pg.*;
@PgType public record Box<T>(T value, int n) {}
