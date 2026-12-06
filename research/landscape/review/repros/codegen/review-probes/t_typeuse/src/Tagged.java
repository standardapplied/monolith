import java.lang.annotation.*; import monolith.pg.*;
@PgType public record Tagged(@Tagged.NonNull String name) {
  @Target(ElementType.TYPE_USE) @interface NonNull {}
}
