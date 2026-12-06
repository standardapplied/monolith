import java.util.UUID; import monolith.pg.*;
@PgType public record Task(UUID id, String title, boolean done, @PgNull String assignee) {}
