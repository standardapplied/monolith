import java.util.UUID;
public class Emit { public static void main(String[] a) throws Exception {
  java.nio.file.Files.write(java.nio.file.Path.of(a[0]), TaskBuilder.of(UUID.fromString("00112233-4455-6677-8899-aabbccddeeff"), "write report", true, 7, "uday").bytes()); } }
