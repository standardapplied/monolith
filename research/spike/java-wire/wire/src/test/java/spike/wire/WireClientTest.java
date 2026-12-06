package spike.wire;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import spike.api.ConnInfo;
import spike.api.DbError;
import spike.api.Param;
import spike.api.Result;

class WireClientTest {

  private static final String SQL = "SELECT id, randomnumber FROM world WHERE id = $1";

  private record Pair(int id, int number) {}

  @Test
  void scramMatchesTheRfc7677Exchange() throws Exception {
    Scram scram = new Scram("user", "pencil", "rOprNGfwEbeRWgbNEkqO");

    assertEquals("n,,n=user,r=rOprNGfwEbeRWgbNEkqO", new String(scram.clientFirst(), UTF_8));
    String clientFinal =
        new String(
            scram.clientFinal(
                "r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,"
                    + "s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096"),
            UTF_8);
    assertEquals(
        "c=biws,r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,"
            + "p=dHzbZapWIk4jUhN+Ute9ytag9zjfMHgsqmmiz7AndVQ=",
        clientFinal);
    scram.verifyServerFinal("v=6rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4=");
    assertTrue(scram.verified());
  }

  @Test
  void scramRefusesAForgedServerSignatureAndAForeignNonce() throws Exception {
    Scram scram = new Scram("user", "pencil", "rOprNGfwEbeRWgbNEkqO");
    assertThrows(
        ProtocolException.class,
        () -> scram.clientFinal("r=someoneElsesNonce,s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096"));
    scram.clientFinal(
        "r=rOprNGfwEbeRWgbNEkqO%hvYDpWUa2RaTCAfuxFIlj)hNlF$k0,s=W22ZaJ0SNY7soEsUEjb6gQ==,i=4096");
    assertThrows(
        ProtocolException.class,
        () -> scram.verifyServerFinal("v=7rriTRBi23WpRR/wtup+mMhUZUn/dB5nLTJRsjl95G4="));
  }

  @Test
  @Timeout(30)
  void aWellFormedScriptedServerYieldsTheRow() throws Exception {
    assertEquals(Result.ok(new Pair(7, 99)), exchangeWith(script(4, 4)));
  }

  @Test
  @Timeout(30)
  void aColumnLengthPastTheMessageEndIsAProtocolError() throws Exception {
    assertEquals(DbError.Kind.PROTOCOL, errorKind(exchangeWith(script(4, 4000))));
  }

  @Test
  @Timeout(30)
  void aNegativeMessageLengthIsAProtocolError() throws Exception {
    byte[] stream = script(4, 4);
    ByteBuffer.wrap(stream).putInt(1, -8);
    assertEquals(DbError.Kind.PROTOCOL, errorKind(exchangeWith(stream)));
  }

  @Test
  @Timeout(30)
  void aStreamCutAtEveryByteIsAnErrorNeverAHang() throws Exception {
    byte[] stream = script(4, 4);
    for (int length = 0; length < stream.length; length++) {
      byte[] cut = new byte[length];
      System.arraycopy(stream, 0, cut, 0, length);
      assertTrue(!exchangeWith(cut).isOk(), "cut at " + length);
    }
  }

  @Test
  @Timeout(120)
  void randomlyCorruptedStreamsNeverThrowOrHang() throws Exception {
    byte[] valid = script(4, 4);
    Random random = new Random(20261122);
    int errors = 0;
    for (int round = 0; round < 3000; round++) {
      byte[] stream = valid.clone();
      for (int flips = 1 + random.nextInt(3); flips > 0; flips--) {
        stream[random.nextInt(stream.length)] = (byte) random.nextInt(256);
      }
      if (!exchangeWith(stream).isOk()) {
        errors++;
      }
    }
    assertTrue(errors > 1500, "most corrupted streams are rejected, got " + errors);
  }

  private static DbError.Kind errorKind(Result<Pair> result) {
    return result instanceof Result.Err<Pair> err ? err.error().kind() : null;
  }

  private static Result<Pair> exchangeWith(byte[] serverBytes) throws Exception {
    try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Thread serving =
          Thread.startVirtualThread(
              () -> {
                try (Socket socket = server.accept()) {
                  socket.getOutputStream().write(serverBytes);
                  socket.shutdownOutput();
                  InputStream in = socket.getInputStream();
                  while (in.read() >= 0) {
                    Thread.onSpinWait();
                  }
                } catch (IOException _) {
                  return;
                }
              });
      ConnInfo info =
          new ConnInfo(server.getInetAddress().getHostAddress(), server.getLocalPort(), "d", "u", null);
      Result<Pair> result =
          switch (PgConnection.connect(info)) {
            case Result.Err<PgConnection> failed -> Result.err(failed.error());
            case Result.Ok<PgConnection> connected -> {
              try (PgConnection connection = connected.value()) {
                yield connection.one(
                    SQL, row -> new Pair(row.getInt(0), row.getInt(1)), Param.int4(7));
              }
            }
          };
      serving.join();
      return result;
    }
  }

  private static byte[] script(int firstColumnLength, int secondColumnLength) throws IOException {
    ByteArrayOutputStream stream = new ByteArrayOutputStream();
    message(stream, 'R', ByteBuffer.allocate(4).putInt(0));
    message(stream, 'S', ByteBuffer.wrap("client_encoding\0UTF8\0".getBytes(UTF_8)).position(21));
    message(stream, 'K', ByteBuffer.allocate(8).putInt(4711).putInt(42));
    message(stream, 'Z', ByteBuffer.allocate(1).put((byte) 'I'));
    message(stream, '1', ByteBuffer.allocate(0));
    message(stream, 't', ByteBuffer.allocate(6).putShort((short) 1).putInt(23));
    ByteBuffer description = ByteBuffer.allocate(64).putShort((short) 2);
    for (String name : new String[] {"id", "randomnumber"}) {
      description.put(name.getBytes(UTF_8)).put((byte) 0);
      description.putInt(16384).putShort((short) 1).putInt(23).putShort((short) 4).putInt(-1);
      description.putShort((short) 1);
    }
    message(stream, 'T', description);
    message(stream, 'Z', ByteBuffer.allocate(1).put((byte) 'I'));
    message(stream, '2', ByteBuffer.allocate(0));
    message(
        stream,
        'D',
        ByteBuffer.allocate(18)
            .putShort((short) 2)
            .putInt(firstColumnLength)
            .putInt(7)
            .putInt(secondColumnLength)
            .putInt(99));
    message(stream, 'C', ByteBuffer.wrap("SELECT 1\0".getBytes(UTF_8)).position(9));
    message(stream, 'Z', ByteBuffer.allocate(1).put((byte) 'I'));
    return stream.toByteArray();
  }

  private static void message(ByteArrayOutputStream stream, char type, ByteBuffer body) {
    stream.write(type);
    stream.writeBytes(ByteBuffer.allocate(4).putInt(4 + body.position()).array());
    stream.write(body.array(), 0, body.position());
  }
}
