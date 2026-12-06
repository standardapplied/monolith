import java.util.UUID; import monolith.pg.*;
@PgType public record User(UUID id, String order, String group, String userID) {}
